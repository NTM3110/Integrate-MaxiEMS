#!/usr/bin/env python3
"""Đóng gói BMSApp + UI có sẵn + dependency Ubuntu offline; không giải nén JAR."""
import argparse
import datetime as dt
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
REPO = ROOT.parent.parent
WORKSPACE = REPO.parent
BMS_JAR = REPO / 'platform/applications/io.openems.edge.application/generated/distributions/executable/BMSApp.jar'
REQUIRED_PACKAGES = {'openjdk-21-jre-headless', 'nginx', 'postgresql', 'python3',
                     'network-manager', 'jq', 'unzip', 'curl', 'ca-certificates', 'sudo',
                     'openssh-server', 'iproute2', 'procps', 'util-linux'}


def sha256(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def tree(root, prefix):
    if not root.is_dir() or root.is_symlink():
        raise ValueError(f'Missing or symlink directory: {root}')
    result = {}
    for path in sorted(root.rglob('*')):
        if path.is_symlink():
            raise ValueError(f'Symlink forbidden: {path}')
        if path.is_file():
            if '__pycache__' in path.parts or path.suffix == '.pyc':
                continue
            if not path.stat().st_size:
                raise ValueError(f'Empty file: {path}')
            result[f'{prefix}/{path.relative_to(root).as_posix()}'] = path
    return result


def package_inventory(directory, architecture):
    """Check actual deb control metadata, not filenames supplied by operator."""
    names = set()
    files = sorted(directory.glob('*.deb'))
    if not files:
        raise ValueError(f'Missing offline .deb packages: {directory}')
    for path in files:
        fields = subprocess.check_output(['dpkg-deb', '-f', str(path), 'Package', 'Architecture'], text=True)
        values = dict(line.split(': ', 1) for line in fields.splitlines())
        if values['Architecture'] not in ('all', architecture):
            raise ValueError(f'Wrong architecture: {path.name}')
        if values['Package'] in names:
            raise ValueError(f'Multiple versions of package: {values["Package"]}')
        names.add(values['Package'])
    missing = REQUIRED_PACKAGES - names
    if missing:
        raise ValueError(f'Incomplete offline packages for {architecture}: {sorted(missing)}')
    return files


def bms_ui_profile(ui):
    """Return and validate the profile that becomes the active appliance config."""
    profile = ui / 'config/device-config.bms.example.json'
    if not profile.is_file() or profile.is_symlink():
        raise ValueError('UI dist must contain config/device-config.bms.example.json')
    config = json.loads(profile.read_text())
    if config.get('device', {}).get('product') != 'bms':
        raise ValueError('BMS UI profile must set device.product to bms')
    enabled = config.get('navigation', {}).get('enabledItems', [])
    if 'ntp-server' not in enabled or 'serial-tcp' not in enabled or 'modbus-server' not in enabled:
        raise ValueError('BMS UI profile must enable NTP, Serial & TCP and Modbus Server pages')
    if config.get('connectivity', {}).get('tcp') is not True:
        raise ValueError('BMS UI profile must enable TCP configuration')
    return profile


def validate_ui_bootstrap(ui):
    """Reject mixed SvelteKit build outputs before publishing a release."""
    html = (ui / 'index.html').read_text()
    html_keys = set(re.findall(r'__sveltekit_[A-Za-z0-9_]+', html))
    if len(html_keys) != 1:
        raise ValueError('UI index.html must contain one SvelteKit bootstrap key')
    referenced = set(re.findall(r'/(?:_app/immutable/[^"\s)]+\.js)', html))
    if not referenced:
        raise ValueError('UI index.html does not reference SvelteKit JavaScript')
    script_keys = set()
    for path in referenced:
        script = ui / path.lstrip('/')
        if not script.is_file() or script.is_symlink():
            raise ValueError(f'UI index.html references missing JavaScript: {path}')
        script_keys.update(re.findall(r'__sveltekit_[A-Za-z0-9_]+', script.read_text()))
    if script_keys != html_keys:
        raise ValueError('UI index.html and JavaScript have different SvelteKit bootstrap keys; rebuild the UI without running check concurrently')


def utc_timestamp(value, label):
    stamp = dt.datetime.fromisoformat(value.replace('Z', '+00:00'))
    if stamp.tzinfo is None:
        raise ValueError(f'{label} must include timezone')
    return stamp.astimezone(dt.timezone.utc)


def validate_arm64_binary(path, label):
    if path is None or path.is_symlink() or not path.is_file():
        raise ValueError(f'Missing regular file for {label}')
    with path.open('rb') as stream:
        header = stream.read(64)
    if (len(header) != 64 or header[:7] != b'\x7fELF\x02\x01\x01'
            or int.from_bytes(header[16:18], 'little') not in (2, 3)
            or int.from_bytes(header[18:20], 'little') != 183):
        raise ValueError(f'{label} must be a 64-bit little-endian AArch64 ELF executable')


def build(jar, ui, packages, architectures, output, revision, source_timestamp, build_timestamp,
          keyboard_gesture=None):
    if not re.fullmatch(r'[0-9a-f]{40}', revision):
        raise ValueError('Git revision must be a full SHA-1 commit ID')
    if jar.is_symlink() or not jar.is_file():
        raise ValueError('BMSApp JAR must be a regular file')
    # Only the ZIP directory is read. Embedded bundles are never extracted.
    with zipfile.ZipFile(jar) as archive:
        required = {'jar/io.openems.core.logger.jar', 'jar/io.openems.edge.bms.bridge.modbus.jar',
                    'jar/io.openems.edge.bms.service.jar', 'jar/io.openems.edge.bms.api.jar',
                    'jar/io.openems.edge.shared.postgresql.jar', 'jar/io.openems.edge.controller.api.rest.jar',
                    'jar/io.openems.edge.controller.modbus.server.jar',
                    'jar/io.openems.edge.controller.iec104.server.jar'}
        if not required.issubset(archive.namelist()):
            raise ValueError('Export BMSApp again: required BMS, database, REST or protocol server bundles missing')
        with zipfile.ZipFile(io.BytesIO(archive.read('jar/io.openems.edge.bms.api.jar'))) as api:
            api_classes = {'io/openems/edge/bms/endpoints/time/BmsTimeJsonApi.class',
                           'io/openems/edge/bms/endpoints/tcp/BmsTcpBridgeJsonApi.class',
                           'io/openems/edge/bms/endpoints/modbus/BmsModbusServerJsonApi.class',
                           'io/openems/edge/bms/endpoints/journal/BmsJournalJsonApi.class'}
            if not api_classes.issubset(api.namelist()):
                raise ValueError('Stale BMS API bundle: build service/API jars before exporting BMSApp')
        with zipfile.ZipFile(io.BytesIO(archive.read('jar/io.openems.edge.bms.service.jar'))) as service:
            service_classes = {
                'io/openems/edge/bms/service/journal/implement/BmsJournalServiceImpl.class',
                'io/openems/edge/bms/service/serial/implement/BmsSerialBridgeServiceImpl.class',
            }
            if not service_classes.issubset(service.namelist()):
                raise ValueError('Stale BMS service bundle: build it before exporting BMSApp')
        with zipfile.ZipFile(io.BytesIO(archive.read('jar/io.openems.edge.bms.bridge.modbus.jar'))) as bridge:
            bridge_classes = {'io/openems/edge/bms/bridge/modbus/api/BatchLogMode.class',
                              'io/openems/edge/bms/bridge/modbus/BmsModbusBatchWorker.class'}
            if not bridge_classes.issubset(bridge.namelist()):
                raise ValueError('Stale BMS batch bridge bundle: build it before exporting BMSApp')
        with zipfile.ZipFile(io.BytesIO(archive.read('jar/io.openems.core.logger.jar'))) as logger:
            logger_class = logger.read('io/openems/core/logger/LoggerConfigurator.class')
            if b'maxiems.bms.batch.log.file' not in logger_class:
                raise ValueError('Stale Core.Logger bundle: build it before exporting BMSApp')
    if not (ui / 'index.html').is_file():
        raise ValueError('UI dist must contain index.html')
    validate_ui_bootstrap(ui)
    keyboard_controller = REPO / 'scripts/maxiems-keyboard-controller'
    keyboard_binary = WORKSPACE / 'scripts/wvkbd-mobintl'
    if keyboard_controller.is_symlink() or not keyboard_controller.is_file():
        raise ValueError('Missing MAXiEMS keyboard controller source')
    if keyboard_binary.is_symlink() or not keyboard_binary.is_file():
        raise ValueError('Missing packaged wvkbd-mobintl binary')
    header = keyboard_binary.read_bytes()[:20]
    if (len(header) < 20 or header[:6] != b'\x7fELF\x02\x01'
            or int.from_bytes(header[18:20], 'little') != 183):
        raise ValueError('wvkbd-mobintl must be a 64-bit little-endian AArch64 ELF binary')
    history = WORKSPACE / 'release.txt'
    if history.is_symlink() or not history.is_file():
        raise ValueError('Missing cumulative release.txt')
    versions = re.findall(r'^v(\d+\.\d+\.\d+) - \d{4}-\d{2}-\d{2}$', history.read_text(), re.M)
    if not versions or not history.read_text().startswith('MaxiEMS Release History\n'):
        raise ValueError('Invalid cumulative release.txt')
    release_version = 'v' + versions[-1]
    files = {
        'release.txt': history,
        'edge/openems.jar': jar,
        'helpers/maxiems-keyboard-controller': keyboard_controller,
        'helpers/wvkbd-mobintl': keyboard_binary,
    }
    for name in ('logo.bmp', 'logo_kernel.bmp'):
        asset = ROOT / 'payload/boot-logos' / name
        if not asset.is_file() or asset.is_symlink():
            raise ValueError(f'Missing boot logo asset: {asset}')
        with asset.open('rb') as stream:
            if asset.stat().st_size < 14 or stream.read(2) != b'BM':
                raise ValueError(f'Invalid BMP boot logo: {asset}')
        files[f'boot-logos/{name}'] = asset
    if 'arm64' in architectures:
        validate_arm64_binary(keyboard_gesture, 'MAXIEMS_KEYBOARD_GESTURE_BINARY')
        files['helpers/maxiems-keyboard-gesture'] = keyboard_gesture
    for directory, prefix in [(ui, 'ui'), (REPO / 'tools/bms-schema', 'database/bms-schema'),
                              (ROOT / 'payload/bootstrap', 'bootstrap'),
                              (ROOT / 'payload/components', 'components'),
                              (ROOT / 'remote/etc', 'remote/etc'), (ROOT / 'remote/usr', 'remote/usr')]:
        files.update(tree(directory, prefix))
    # The source dist may retain unified config for local development. Every BMS
    # appliance payload activates the reviewed BMS-only profile deterministically.
    files['ui/config/device-config.json'] = bms_ui_profile(ui)
    for architecture in architectures:
        directory = packages / architecture
        package_inventory(directory, architecture)
        files.update(tree(directory, f'prerequisites/ubuntu-24.04/{architecture}'))
    metadata = [{'path': name, 'length': path.stat().st_size, 'sha256': sha256(path)}
                for name, path in sorted(files.items())]
    if len(metadata) > 10000 or sum(f['length'] for f in metadata) > 4 * 1024**3:
        raise ValueError('Payload exceeds deployer limits')
    canonical = ''.join(f'{f["path"]}\0{f["length"]}\0{f["sha256"]}\n' for f in metadata)
    digest = hashlib.sha256(canonical.encode()).hexdigest()
    source_stamp = utc_timestamp(source_timestamp, 'Source timestamp')
    build_stamp = utc_timestamp(build_timestamp, 'Build timestamp')
    build_timestamp_utc = build_stamp.strftime('%Y-%m-%dT%H:%M:%SZ')
    release_id = build_stamp.strftime('%Y%m%d%H%M%S') + '-' + digest[:12]
    manifest = {'formatVersion': 2, 'releaseVersion': release_version, 'releaseId': release_id, 'gitRevision': revision,
                'sourceTimestampUtc': source_stamp.strftime('%Y-%m-%dT%H:%M:%SZ'),
                'buildTimestampUtc': build_timestamp_utc,
                'sourcePaths': [{'kind': 'edge', 'path': str(BMS_JAR.relative_to(REPO))},
                                {'kind': 'ui', 'path': 'operator-supplied UI dist'}],
                'supportedTargets': {'ubuntuVersions': ['24.04'], 'architectures': architectures},
                'payloadHash': digest,
                'files': metadata}
    output.parent.mkdir(parents=True, exist_ok=True)
    checksum_output = output.with_suffix(output.suffix + '.sha256')
    release_info_output = output.with_suffix(output.suffix + '.manifest.json')
    for candidate in (output, checksum_output, release_info_output):
        if candidate.exists():
            raise ValueError(f'Output exists: {candidate}')
    fd, temporary = tempfile.mkstemp(prefix='.payload-', dir=output.parent)
    os.close(fd)
    try:
        with zipfile.ZipFile(temporary, 'w', zipfile.ZIP_DEFLATED) as archive:
            for item in metadata:
                info = zipfile.ZipInfo(item['path'], (1980, 1, 1, 0, 0, 0))
                info.compress_type = zipfile.ZIP_DEFLATED
                info.external_attr = 0o100644 << 16
                with files[item['path']].open('rb') as source, archive.open(info, 'w') as target:
                    shutil.copyfileobj(source, target, length=1024*1024)
                if sha256(files[item['path']]) != item['sha256']:
                    raise ValueError(f'Source changed while packaging: {item["path"]}')
            archive.writestr(zipfile.ZipInfo('manifest.json', (1980, 1, 1, 0, 0, 0)),
                             json.dumps(manifest, indent=2) + '\n')
        if Path(temporary).stat().st_size > 2 * 1024**3:
            raise ValueError('Payload exceeds 2 GiB archive limit')
        os.replace(temporary, output)
    finally:
        Path(temporary).unlink(missing_ok=True)
    archive_hash = sha256(output)
    checksum_output.write_text(f'{archive_hash}  {output.name}\n')
    release_info = {
        'formatVersion': 2,
        'releaseId': release_id,
        'releaseVersion': release_version,
        'buildTimestampUtc': build_timestamp_utc,
        'sourceTimestampUtc': manifest['sourceTimestampUtc'],
        'gitRevision': revision,
        'payloadHash': digest,
        'payloadArchiveSha256': archive_hash,
        'payloadFile': output.name,
        'checksumFile': checksum_output.name,
    }
    release_info_output.write_text(json.dumps(release_info, indent=2) + '\n')
    return release_info


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, default=BMS_JAR)
    parser.add_argument('--ui-dist', type=Path, required=True)
    parser.add_argument('--packages', type=Path, required=True, help='Root containing amd64/ and/or arm64/ .deb files')
    parser.add_argument('--architecture', choices=['amd64', 'arm64'], action='append', required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--build-backend', action='store_true')
    args = parser.parse_args()
    gesture_path = os.environ.get('MAXIEMS_KEYBOARD_GESTURE_BINARY')
    keyboard_gesture = Path(gesture_path) if gesture_path else None
    if 'arm64' in args.architecture:
        validate_arm64_binary(keyboard_gesture, 'MAXIEMS_KEYBOARD_GESTURE_BINARY')
    if args.build_backend:
        subprocess.run(['bash', './gradlew', ':io.openems.core.logger:jar', ':io.openems.edge.bms.bridge.modbus:jar',
                        ':io.openems.edge.bms.service:jar',
                        ':io.openems.edge.bms.api:jar', ':io.openems.edge.controller.bms:jar',
                        ':io.openems.edge.controller.modbus.server:jar', ':io.openems.edge.controller.iec104.server:jar',
                        '--rerun-tasks', '--offline', '--console=plain'], cwd=REPO, check=True)
        for task in ('resolve.BMSApp', 'export.BMSApp'):
            subprocess.run(['bash', './gradlew', task, '--rerun', '--offline', '--console=plain'], cwd=REPO, check=True)
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=REPO, text=True).strip()
    source_timestamp = subprocess.check_output(
        ['git', 'show', '-s', '--format=%cI', 'HEAD'], cwd=REPO, text=True).strip()
    build_timestamp = dt.datetime.now(dt.timezone.utc).isoformat()
    release_info = build(args.jar, args.ui_dist, args.packages, sorted(set(args.architecture)),
                         args.output, revision, source_timestamp, build_timestamp, keyboard_gesture)
    print(json.dumps({'releaseId': release_info['releaseId'], 'output': str(args.output),
                      'payloadArchiveSha256': release_info['payloadArchiveSha256']}))


if __name__ == '__main__':
    main()
