import hashlib
import io
import importlib.util
import json
from pathlib import Path
import subprocess
import struct
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('payload', ROOT / 'build-bms-payload.py')
payload = importlib.util.module_from_spec(spec)
spec.loader.exec_module(payload)


class BmsPayloadTest(unittest.TestCase):
    def test_mixed_sveltekit_build_is_rejected_before_packaging(self):
        with tempfile.TemporaryDirectory() as temporary:
            ui = Path(temporary)
            script = ui / '_app/immutable/chunks/runtime.js'
            script.parent.mkdir(parents=True)
            (ui / 'index.html').write_text(
                '<script>__sveltekit_old = {base:""};</script>'
                '<link href="/_app/immutable/chunks/runtime.js" rel="modulepreload">')
            script.write_text('globalThis.__sveltekit_new.data = {};')
            with self.assertRaisesRegex(ValueError, 'different SvelteKit bootstrap keys'):
                payload.validate_ui_bootstrap(ui)

    def test_build_identity_is_separate_from_verified_cumulative_history(self):
        builder = (ROOT / 'build-bms-release.sh').read_text()
        target = (ROOT / 'remote/usr/local/libexec/maxiems-deploy-ops').read_text()
        expression = r'"releaseId=\(.releaseId)\nbuildTimestampUtc=\(.buildTimestampUtc)\ngitRevision=\(.gitRevision)\npayloadHash=\(.payloadHash)"'
        self.assertIn(expression, builder)
        self.assertIn(expression, target)
        self.assertIn('"$output/build-info.txt"', builder)
        self.assertIn('unzip -p "$output/payload.zip" release.txt', builder)
        self.assertLess(target.index("'payload file inventory mismatch'"),
                        target.index('> "$staging/build-info.txt"'))
        self.assertIn("/usr/bin/printf 'build-info.txt\\n' >> \"$expected_files\"", target)
        self.assertIn("'installed release identity mismatch'", target)

        manifest = {'releaseId': '20261013010000-123456789abc',
                    'buildTimestampUtc': '2026-10-13T01:00:00Z',
                    'gitRevision': 'a' * 40, 'payloadHash': '1' * 64}
        actual = subprocess.check_output(['jq', '-r', expression], input=json.dumps(manifest), text=True)
        self.assertEqual('releaseId=20261013010000-123456789abc\n'
                         'buildTimestampUtc=2026-10-13T01:00:00Z\n'
                         f'gitRevision={"a" * 40}\n'
                         f'payloadHash={"1" * 64}\n', actual)

    def test_release_checksums_expose_canonical_payload_hash(self):
        script = (ROOT / 'build-bms-release.sh').read_text()

        self.assertIn("printf '# payloadHash: %s\\n' \"$payload_hash\"", script)
        self.assertIn("jq -er '.payloadHash", script)

    def test_archive_matches_manifest_and_is_reproducible(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            jar = root / 'BMSApp.jar'
            with zipfile.ZipFile(jar, 'w') as archive:
                for bundle in ('bms.bridge.modbus', 'bms.service', 'bms.api', 'shared.postgresql', 'controller.api.rest',
                               'controller.modbus.server', 'controller.iec104.server'):
                    inner = io.BytesIO()
                    with zipfile.ZipFile(inner, 'w') as content:
                        content.writestr('io/openems/edge/bms/endpoints/time/BmsTimeJsonApi.class', b'fixture')
                        content.writestr('io/openems/edge/bms/endpoints/tcp/BmsTcpBridgeJsonApi.class', b'fixture')
                        content.writestr('io/openems/edge/bms/endpoints/modbus/BmsModbusServerJsonApi.class', b'fixture')
                        content.writestr('io/openems/edge/bms/endpoints/journal/BmsJournalJsonApi.class', b'fixture')
                        content.writestr('io/openems/edge/bms/service/journal/implement/BmsJournalServiceImpl.class', b'fixture')
                        content.writestr('io/openems/edge/bms/service/serial/implement/BmsSerialBridgeServiceImpl.class', b'fixture')
                        content.writestr('io/openems/edge/bms/bridge/modbus/api/BatchLogMode.class', b'fixture')
                        content.writestr('io/openems/edge/bms/bridge/modbus/BmsModbusBatchWorker.class', b'fixture')
                    archive.writestr(f'jar/io.openems.edge.{bundle}.jar', inner.getvalue())
                logger = io.BytesIO()
                with zipfile.ZipFile(logger, 'w') as content:
                    content.writestr('io/openems/core/logger/LoggerConfigurator.class',
                                     b'maxiems.bms.batch.log.file')
                archive.writestr('jar/io.openems.core.logger.jar', logger.getvalue())
            ui = root / 'ui'
            (ui / 'config').mkdir(parents=True)
            (ui / '_app/immutable/chunks').mkdir(parents=True)
            (ui / 'index.html').write_text(
                '<html><script>__sveltekit_test = {base:""};</script>'
                '<link href="/_app/immutable/chunks/runtime.js" rel="modulepreload"></html>')
            (ui / '_app/immutable/chunks/runtime.js').write_text(
                'globalThis.__sveltekit_test.data = {};')
            (ui / 'config/device-config.json').write_text('{"device":{"product":"unified"}}')
            (ui / 'config/device-config.bms.example.json').write_text(json.dumps({
                'device': {'product': 'bms'},
                'navigation': {'enabledItems': ['serial-tcp', 'ntp-server', 'modbus-server']},
                'connectivity': {'tcp': True},
            }))
            packages = root / 'packages'
            (packages / 'arm64').mkdir(parents=True)
            (packages / 'arm64/test.deb').write_bytes(b'offline-package-fixture')
            # Existing packaged executable supplies a real ARM64 ELF container for the fixture.
            gesture = payload.WORKSPACE / 'scripts/wvkbd-mobintl'
            with patch.object(payload, 'package_inventory'):
                for name in ('a.zip', 'b.zip'):
                    payload.build(jar, ui, packages, ['arm64'], root / name, 'a' * 40,
                                  '2026-09-30T03:34:22Z', '2026-10-05T08:16:56+07:00', gesture)
            self.assertEqual(payload.sha256(root / 'a.zip'), payload.sha256(root / 'b.zip'))
            with zipfile.ZipFile(root / 'a.zip') as archive:
                manifest = json.loads(archive.read('manifest.json'))
                self.assertEqual(2, manifest['formatVersion'])
                self.assertEqual([line.split(' - ', 1)[0] for line in
                                  (payload.WORKSPACE / 'release.txt').read_text().splitlines()
                                  if line.startswith('v') and ' - ' in line][-1], manifest['releaseVersion'])
                self.assertEqual((payload.WORKSPACE / 'release.txt').read_bytes(),
                                 archive.read('release.txt'))
                self.assertIn(b'v0.0.21 - 2026-08-26', archive.read('release.txt'))
                self.assertNotIn('build-info.txt', archive.namelist())
                self.assertEqual('2026-09-30T03:34:22Z', manifest['sourceTimestampUtc'])
                self.assertEqual('2026-10-05T01:16:56Z', manifest['buildTimestampUtc'])
                self.assertEqual('20261005011656-' + manifest['payloadHash'][:12],
                                 manifest['releaseId'])
                self.assertEqual(['arm64'], manifest['supportedTargets']['architectures'])
                for item in manifest['files']:
                    content = archive.read(item['path'])
                    self.assertEqual(item['length'], len(content))
                    self.assertEqual(item['sha256'], hashlib.sha256(content).hexdigest())
                for name in ('logo.bmp', 'logo_kernel.bmp'):
                    self.assertEqual((ROOT / 'payload/boot-logos' / name).read_bytes(),
                                     archive.read(f'boot-logos/{name}'))
                self.assertIn('remote/usr/local/libexec/maxiems-bms-setup', archive.namelist())
                migrations = sorted(name for name in archive.namelist() if name.startswith('database/bms-schema/'))
                self.assertEqual([f'{number:03}' for number in range(1, 18)],
                                 [Path(name).name[:3] for name in migrations])
                for name in migrations:
                    self.assertEqual((payload.REPO / 'tools/bms-schema' / Path(name).name).read_bytes(),
                                     archive.read(name))
                self.assertIn('remote/etc/systemd/system/maxiems-kiosk.service', archive.namelist())
                self.assertNotIn('remote/etc/systemd/user/maxiems-kiosk.service', archive.namelist())
                self.assertIn('remote/etc/sway/maxiems-kiosk.conf', archive.namelist())
                self.assertNotIn('remote/etc/xdg/autostart/maxiems-kiosk.desktop', archive.namelist())
                self.assertIn('remote/usr/local/libexec/maxiems-kiosk-supervisor', archive.namelist())
                self.assertIn('remote/usr/local/libexec/maxiems-kiosk-ops', archive.namelist())
                self.assertIn('helpers/maxiems-keyboard-controller', archive.namelist())
                self.assertIn('helpers/wvkbd-mobintl', archive.namelist())
                self.assertEqual(gesture.read_bytes(), archive.read('helpers/maxiems-keyboard-gesture'))
                self.assertIn('remote/usr/local/sbin/maxiems-keyboard', archive.namelist())
                self.assertIn(
                    'remote/etc/systemd/system/getty@tty1.service.d/'
                    '90-maxiems-kiosk-autologin.conf', archive.namelist())
                self.assertIn('remote/etc/profile.d/90-maxiems-kiosk-sway.sh', archive.namelist())
                kiosk_unit = archive.read('remote/etc/systemd/system/maxiems-kiosk.service').decode()
                self.assertIn('User=admin\nGroup=admin', kiosk_unit)
                self.assertIn('[Install]\nWantedBy=multi-user.target', kiosk_unit)
                kiosk_ops = archive.read('remote/usr/local/libexec/maxiems-kiosk-ops').decode()
                self.assertIn('/usr/bin/systemctl enable maxiems-kiosk.service', kiosk_ops)
                self.assertIn("legacy_user_unit='/etc/systemd/user/maxiems-kiosk.service'", kiosk_ops)
                self.assertIn('/usr/bin/systemctl enable getty@tty1.service', kiosk_ops)
                self.assertIn('/var/lib/maxiems/kbd', kiosk_ops)
                sway = archive.read('remote/etc/sway/maxiems-kiosk.conf').decode()
                self.assertIn('output DSI-1 transform 270', sway)
                wallpaper='remote/usr/share/maxiems/logoAT_1280x800.png'
                self.assertIn('output * bg /opt/maxiems/current/' + wallpaper + ' fit #ffffff', sway)
                self.assertEqual((ROOT / wallpaper).read_bytes(), archive.read(wallpaper))
                self.assertEqual((1280,800), struct.unpack('>II', archive.read(wallpaper)[16:24]))
                self.assertNotIn('output DSI-1 transform 90', sway)
                self.assertIn('calibration_matrix 0 -1 1 1 0 0', sway)
                keyboard_controller = archive.read(
                    'helpers/maxiems-keyboard-controller').decode()
                self.assertIn('pgrep -u "$EUID" -f', keyboard_controller)
                self.assertIn('if stop_keyboard; then', keyboard_controller)
                self.assertIn('"$keyboard" --non-exclusive &', keyboard_controller)
                self.assertIn('"$keyboard" --non-exclusive -l dialer &', keyboard_controller)
                self.assertNotIn('wait "$keyboard_pid"', keyboard_controller)
                keyboard = archive.read('helpers/wvkbd-mobintl')
                self.assertEqual(b'\x7fELF\x02\x01', keyboard[:6])
                self.assertEqual(183, int.from_bytes(keyboard[18:20], 'little'))
                getty = archive.read(
                    'remote/etc/systemd/system/getty@tty1.service.d/'
                    '90-maxiems-kiosk-autologin.conf').decode()
                self.assertIn('--autologin admin', getty)
                profile = archive.read('remote/etc/profile.d/90-maxiems-kiosk-sway.sh').decode()
                self.assertIn('SSH_CONNECTION', profile)
                self.assertIn('/dev/tty1', profile)
                self.assertIn('exec /usr/bin/sway', profile)
                self.assertNotIn(
                    'remote/usr/local/libexec/maxiems-kiosk-session-start', archive.namelist())
                managed = json.loads(archive.read('components/managed-components.v1.json'))
                self.assertTrue(all(component['updateOnly'] for component in managed['components']))
                self.assertEqual({'ctrlApiRest0', 'ctrlApiWebsocket0', 'rrd4j0'},
                                 {component['id'] for component in managed['components']})
                rrd = next(component for component in managed['components']
                           if component['id'] == 'rrd4j0')
                self.assertEqual('Timedata.Rrd4j', rrd['factoryPid'])
                self.assertEqual({'enabled': False}, rrd['properties'])
                sudoers = archive.read('remote/etc/sudoers.d/maxiems-deployer').decode()
                self.assertIn('maxiems-deploy-helper bms-setup real', sudoers)
                self.assertIn('maxiems-deploy-helper bms-setup demo', sudoers)
                self.assertNotIn('maxiems-deploy-helper bms-setup *', sudoers)
                self.assertIn('maxiems-deploy-helper bms-migrate-demo-to-real,', sudoers)
                self.assertNotIn('maxiems-deploy-helper bms-migrate-demo-to-real *', sudoers)
                self.assertIn('maxiems-deploy-helper bms-migrate-real-to-demo,', sudoers)
                self.assertNotIn('maxiems-deploy-helper bms-migrate-real-to-demo *', sudoers)
                self.assertIn('/usr/local/sbin/maxiems-keyboard normal', sudoers)
                self.assertIn('/usr/local/sbin/maxiems-keyboard dialer', sudoers)
                self.assertIn('/usr/local/sbin/maxiems-keyboard hide', sudoers)
                self.assertIn('/usr/local/sbin/maxiems-journal-helper status', sudoers)
                self.assertIn('/usr/local/sbin/maxiems-journal-helper configure *', sudoers)
                edge_unit = archive.read('remote/etc/systemd/system/maxiems-edge.service').decode()
                self.assertIn('LogNamespace=maxiems-edge', edge_unit)
                journal_limits = archive.read(
                    'remote/etc/systemd/journald@maxiems-edge.conf.d/60-maxiems-limits.conf').decode()
                self.assertIn('SystemMaxUse=128M', journal_limits)
                deploy_helper = archive.read('remote/usr/local/libexec/maxiems-deploy-helper').decode()
                self.assertIn("$2\" == 'real' || \"$2\" == 'demo'", deploy_helper)
                deploy_ops = archive.read('remote/usr/local/libexec/maxiems-deploy-ops').decode()
                self.assertIn('maxiems-bms-setup setup "$2"', deploy_ops)
                active = json.loads(archive.read('ui/config/device-config.json'))
                self.assertEqual('bms', active['device']['product'])
                self.assertTrue(active['connectivity']['tcp'])
                for helper in ('maxiems-network-helper', 'maxiems-time-helper', 'maxiems-journal-helper', 'maxiems-system-helper'):
                    self.assertIn(f'remote/usr/local/sbin/{helper}', archive.namelist())
                    self.assertNotIn(f'remote/usr/local/libexec/{helper}', archive.namelist())
                self.assertFalse(any('__pycache__' in name or name.endswith('.pyc')
                                     for name in archive.namelist()))
                self.assertNotIn('config-bms/', archive.namelist())
                self.assertEqual(len(manifest['files']) + 1, len(archive.namelist()))
            release_info = json.loads((root / 'a.zip.manifest.json').read_text())
            archive_hash = payload.sha256(root / 'a.zip')
            self.assertEqual('20261005011656-' + manifest['payloadHash'][:12],
                             release_info['releaseId'])
            self.assertEqual(manifest['releaseId'], release_info['releaseId'])
            self.assertEqual(manifest['releaseVersion'], release_info['releaseVersion'])
            self.assertEqual(archive_hash, release_info['payloadArchiveSha256'])
            self.assertEqual(manifest['payloadHash'], release_info['payloadHash'])
            self.assertEqual(manifest['sourceTimestampUtc'], release_info['sourceTimestampUtc'])
            self.assertEqual(manifest['buildTimestampUtc'], release_info['buildTimestampUtc'])
            self.assertEqual('a' * 40, release_info['gitRevision'])
            self.assertEqual(f'{archive_hash}  a.zip\n', (root / 'a.zip.sha256').read_text())

    def test_tree_excludes_python_bytecode(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'helper').write_text('#!/usr/bin/python3\n')
            cache = root / '__pycache__'
            cache.mkdir()
            (cache / 'helper.cpython-312.pyc').write_bytes(b'generated')
            (root / 'stale.pyc').write_bytes(b'generated')

            self.assertEqual({'remote/helper': root / 'helper'}, payload.tree(root, 'remote'))

    def test_rejects_stale_api_bundle_before_packaging(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            jar = root / 'BMSApp.jar'
            inner = io.BytesIO()
            with zipfile.ZipFile(inner, 'w') as content:
                content.writestr('old-api.class', b'fixture')
            with zipfile.ZipFile(jar, 'w') as archive:
                for bundle in ('bms.bridge.modbus', 'bms.service', 'bms.api', 'shared.postgresql', 'controller.api.rest',
                               'controller.modbus.server', 'controller.iec104.server'):
                    archive.writestr(f'jar/io.openems.edge.{bundle}.jar', inner.getvalue())
                archive.writestr('jar/io.openems.core.logger.jar', inner.getvalue())
            with self.assertRaisesRegex(ValueError, 'Stale BMS API'):
                payload.build(jar, root / 'ui', root / 'packages', ['arm64'], root / 'out.zip',
                              'a' * 40, '2026-10-01T00:00:00Z', '2026-10-05T00:00:00Z')

    def test_rejects_stale_logger_bundle_before_packaging(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            jar = root / 'BMSApp.jar'
            api = io.BytesIO()
            with zipfile.ZipFile(api, 'w') as content:
                for name in ('time/BmsTimeJsonApi', 'tcp/BmsTcpBridgeJsonApi',
                             'modbus/BmsModbusServerJsonApi', 'journal/BmsJournalJsonApi'):
                    content.writestr(f'io/openems/edge/bms/endpoints/{name}.class', b'fixture')
            with zipfile.ZipFile(jar, 'w') as archive:
                service = io.BytesIO()
                with zipfile.ZipFile(service, 'w') as content:
                    content.writestr('io/openems/edge/bms/service/journal/implement/BmsJournalServiceImpl.class', b'fixture')
                    content.writestr('io/openems/edge/bms/service/serial/implement/BmsSerialBridgeServiceImpl.class', b'fixture')
                bridge = io.BytesIO()
                with zipfile.ZipFile(bridge, 'w') as content:
                    content.writestr('io/openems/edge/bms/bridge/modbus/api/BatchLogMode.class', b'fixture')
                    content.writestr('io/openems/edge/bms/bridge/modbus/BmsModbusBatchWorker.class', b'fixture')
                archive.writestr('jar/io.openems.edge.bms.service.jar', service.getvalue())
                archive.writestr('jar/io.openems.edge.bms.bridge.modbus.jar', bridge.getvalue())
                for bundle in ('shared.postgresql', 'controller.api.rest', 'controller.modbus.server',
                               'controller.iec104.server'):
                    archive.writestr(f'jar/io.openems.edge.{bundle}.jar', b'fixture')
                archive.writestr('jar/io.openems.edge.bms.api.jar', api.getvalue())
                logger = io.BytesIO()
                with zipfile.ZipFile(logger, 'w') as content:
                    content.writestr('io/openems/core/logger/LoggerConfigurator.class', b'old logger')
                archive.writestr('jar/io.openems.core.logger.jar', logger.getvalue())
            with self.assertRaisesRegex(ValueError, 'Stale Core.Logger'):
                payload.build(jar, root / 'ui', root / 'packages', ['arm64'], root / 'out.zip',
                              'a' * 40, '2026-10-01T00:00:00Z', '2026-10-05T00:00:00Z')

    def test_rejects_stale_batch_bridge_before_packaging(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            jar = root / 'BMSApp.jar'
            api = io.BytesIO()
            with zipfile.ZipFile(api, 'w') as content:
                for name in ('time/BmsTimeJsonApi', 'tcp/BmsTcpBridgeJsonApi',
                             'modbus/BmsModbusServerJsonApi', 'journal/BmsJournalJsonApi'):
                    content.writestr(f'io/openems/edge/bms/endpoints/{name}.class', b'fixture')
            service = io.BytesIO()
            with zipfile.ZipFile(service, 'w') as content:
                content.writestr('io/openems/edge/bms/service/journal/implement/BmsJournalServiceImpl.class', b'fixture')
                content.writestr('io/openems/edge/bms/service/serial/implement/BmsSerialBridgeServiceImpl.class', b'fixture')
            bridge = io.BytesIO()
            with zipfile.ZipFile(bridge, 'w') as content:
                content.writestr('old-batch-worker.class', b'fixture')
            logger = io.BytesIO()
            with zipfile.ZipFile(logger, 'w') as content:
                content.writestr('io/openems/core/logger/LoggerConfigurator.class',
                                 b'maxiems.bms.batch.log.file')
            with zipfile.ZipFile(jar, 'w') as archive:
                archive.writestr('jar/io.openems.edge.bms.api.jar', api.getvalue())
                archive.writestr('jar/io.openems.edge.bms.service.jar', service.getvalue())
                archive.writestr('jar/io.openems.edge.bms.bridge.modbus.jar', bridge.getvalue())
                archive.writestr('jar/io.openems.core.logger.jar', logger.getvalue())
                for bundle in ('shared.postgresql', 'controller.api.rest', 'controller.modbus.server',
                               'controller.iec104.server'):
                    archive.writestr(f'jar/io.openems.edge.{bundle}.jar', b'fixture')
            with self.assertRaisesRegex(ValueError, 'Stale BMS batch bridge'):
                payload.build(jar, root / 'ui', root / 'packages', ['arm64'], root / 'out.zip',
                              'a' * 40, '2026-10-01T00:00:00Z', '2026-10-05T00:00:00Z')

    def test_bms_profile_rejects_unified_or_missing_tcp(self):
        with tempfile.TemporaryDirectory() as temporary:
            ui = Path(temporary)
            (ui / 'config').mkdir()
            profile = ui / 'config/device-config.bms.example.json'
            profile.write_text(json.dumps({'device': {'product': 'unified'}}))
            with self.assertRaisesRegex(ValueError, 'device.product'):
                payload.bms_ui_profile(ui)
            profile.write_text(json.dumps({
                'device': {'product': 'bms'},
                'navigation': {'enabledItems': ['serial-tcp', 'ntp-server', 'modbus-server']},
                'connectivity': {'tcp': False},
            }))
            with self.assertRaisesRegex(ValueError, 'enable TCP'):
                payload.bms_ui_profile(ui)

    def test_gesture_input_rejects_non_arm64_binary(self):
        with tempfile.TemporaryDirectory() as temporary:
            executable = Path(temporary) / 'gesture'
            header = bytearray((payload.WORKSPACE / 'scripts/wvkbd-mobintl').read_bytes()[:64])
            header[18:20] = (62).to_bytes(2, 'little')
            executable.write_bytes(header)
            with self.assertRaisesRegex(ValueError, 'AArch64 ELF executable'):
                payload.validate_arm64_binary(executable, 'gesture')

    def test_rejects_wrong_architecture_and_missing_packages(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'one.deb').write_bytes(b'fixture')
            with patch.object(payload.subprocess, 'check_output', return_value='Package: nginx\nArchitecture: arm64\n'):
                with self.assertRaisesRegex(ValueError, 'Wrong architecture'):
                    payload.package_inventory(root, 'amd64')
            with patch.object(payload.subprocess, 'check_output', return_value='Package: nginx\nArchitecture: amd64\n'):
                with self.assertRaisesRegex(ValueError, 'Incomplete offline packages'):
                    payload.package_inventory(root, 'amd64')

    def test_rejects_symlink_tree(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'file').write_text('data')
            (root / 'link').symlink_to(root / 'file')
            with self.assertRaisesRegex(ValueError, 'Symlink'):
                payload.tree(root, 'ui')


if __name__ == '__main__':
    unittest.main()
