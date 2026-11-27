"""Tái cài release còn giữ sau uninstall; fixture không sửa hệ thống thật."""
import hashlib
import json
from pathlib import Path
import shutil
import stat
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
OPS = (ROOT / 'remote/usr/local/libexec/maxiems-deploy-ops').read_text()


def function(name):
    start = OPS.index(name + '() {')
    return OPS[start:OPS.index('\n}\n', start) + 2]


class RetainedReleaseTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.addCleanup(self.cleanup)
        self.releases = self.root / 'releases'
        self.incoming = self.root / 'incoming'
        self.transaction = self.root / 'transaction'
        self.lock = self.root / 'lock'
        for p in (self.releases, self.incoming, self.transaction, self.lock):
            p.mkdir()
        self.make_archive()
        self.script = '\n'.join([
            'set -euo pipefail', 'die() { echo "$1" >&2; exit 64; }',
            'active_transaction_is() { true; }',
            'require_regular_no_symlink() { [[ -f "$1" && ! -L "$1" ]] || die unsafe; }',
            'transaction_dir() { printf "%s" "$TEST_TRANSACTION"; }',
            'restore_path() { :; }', 'restore_service() { :; }',
            function('stage_release'), function('abort_transaction'),
        ]).replace('/usr/bin/chown -R root:root', '/usr/bin/true').replace('/usr/bin/systemctl', '/usr/bin/true').replace('--owner=root --group=root ', '')
        self.script += '\nMANAGED_WEBSOCKET_CONFIG="$1/websocket.config"\nMAXIEMS_ROOT="$1"\nMAXIEMS_RELEASES="$1/releases"\nMAXIEMS_INCOMING="$1/incoming"\nTEST_TRANSACTION="$1/transaction"\nMAXIEMS_DEPLOY_LOCK="$1/lock"\n'

    def make_archive(self, include_gesture=False):
        files = {'edge/openems.jar': b'backend', 'ui/index.html': b'frontend',
                 'helpers/maxiems-keyboard-controller': b'keyboard', 'helpers/wvkbd-mobintl': b'binary'}
        if include_gesture:
            files['helpers/maxiems-keyboard-gesture'] = b'gesture'
        inventory = [{'path': path, 'length': len(data), 'sha256': hashlib.sha256(data).hexdigest()}
                     for path, data in sorted(files.items())]
        canonical = ''.join(f"{f['path']}\0{f['length']}\0{f['sha256']}\n" for f in inventory).encode()
        payload_hash = hashlib.sha256(canonical).hexdigest()
        self.release_id = '20261027000000-' + payload_hash[:12]
        self.destination = self.releases / self.release_id
        manifest = {'formatVersion': 2, 'releaseId': self.release_id,
                    'buildTimestampUtc': '2026-10-27T00:00:00Z', 'payloadHash': payload_hash,
                    'gitRevision': 'a' * 40, 'files': inventory}
        archive = self.root / 'fixture.zip'
        with zipfile.ZipFile(archive, 'w') as z:
            z.writestr('manifest.json', json.dumps(manifest))
            for path, data in files.items():
                z.writestr(path, data)
        self.archive = archive.read_bytes()
        self.archive_hash = hashlib.sha256(self.archive).hexdigest()

    def cleanup(self):
        for p in self.root.rglob('*'):
            if p.is_dir() and not p.is_symlink():
                p.chmod(0o755)
        self.tmp.cleanup()

    def run_script(self, action):
        return subprocess.run(['bash', '-c', self.script + action, 'fixture', str(self.root)],
                              capture_output=True, text=True)

    def stage(self):
        (self.incoming / 'upload.zip').write_bytes(self.archive)
        return self.run_script(f'stage_release {self.release_id} upload.zip {self.archive_hash}\n')

    def retain(self, known_good=False):
        result = self.stage()
        self.assertEqual(0, result.returncode, result.stderr)
        self.destination.chmod(0o755)
        if known_good:
            (self.destination / '.maxiems-known-good').touch()
        for p in self.transaction.iterdir():
            p.unlink()

    def test_retained_identical_release_reused_without_current_link(self):
        self.retain(known_good=True)
        before = (self.destination / 'edge/openems.jar').stat().st_ino
        result = self.stage()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse((self.transaction / 'release-created').exists())
        self.assertFalse((self.root / 'current').exists())
        self.assertEqual(before, (self.destination / 'edge/openems.jar').stat().st_ino)
        self.assertEqual('staged\n', (self.transaction / 'status').read_text())

    def test_gesture_helper_is_staged_as_read_only_executable(self):
        self.make_archive(include_gesture=True)
        result = self.stage()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(0o555, stat.S_IMODE(
            (self.destination / 'helpers/maxiems-keyboard-gesture').stat().st_mode))

    def test_modified_partial_extra_or_linked_release_is_rejected_without_replacement(self):
        for change in ('modified', 'partial', 'extra', 'symlink', 'directory-link', 'special', 'marker'):
            with self.subTest(change=change):
                self.retain()
                target = self.destination / 'ui/index.html'
                target.parent.chmod(0o755)
                target.chmod(0o644)
                if change == 'modified':
                    target.write_bytes(b'changed')
                elif change == 'partial':
                    target.unlink()
                elif change == 'extra':
                    (self.destination / 'extra').write_text('operator')
                elif change == 'symlink':
                    target.unlink()
                    target.symlink_to(self.root / 'fixture.zip')
                elif change == 'directory-link':
                    target.unlink()
                    target.parent.rmdir()
                    target.parent.symlink_to(self.root)
                elif change == 'special':
                    import os
                    os.mkfifo(self.destination / 'fifo')
                else:
                    (self.destination / '.maxiems-known-good').write_text('invalid')
                inode = self.destination.stat().st_ino
                result = self.stage()
                self.assertEqual(64, result.returncode, result.stderr)
                self.assertEqual(inode, self.destination.stat().st_ino)
                self.assertFalse((self.transaction / 'release-created').exists())
                self.cleanup_release()

    def cleanup_release(self):
        for p in self.destination.rglob('*'):
            if p.is_dir() and not p.is_symlink():
                p.chmod(0o755)
        shutil.rmtree(self.destination)
        for p in self.transaction.iterdir():
            p.unlink()

    def test_destination_symlink_rejected(self):
        self.destination.symlink_to(self.root, target_is_directory=True)
        self.assertEqual(64, self.stage().returncode)
        self.assertTrue(self.destination.is_symlink())

    def test_rollback_keeps_preexisting_release_but_removes_new_release(self):
        self.retain()
        self.assertEqual(0, self.stage().returncode)
        result = self.run_script(f'abort_transaction {self.release_id}\n')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(self.destination.is_dir())
        self.cleanup_release()
        self.lock.mkdir(exist_ok=True)
        self.assertEqual(0, self.stage().returncode)
        self.destination.chmod(0o755)
        for p in self.destination.rglob('*'):
            if p.is_dir():
                p.chmod(0o755)
        result = self.run_script(f'abort_transaction {self.release_id}\n')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(self.destination.exists())

    def test_invalid_archive_still_rejected_even_if_retained_release_matches(self):
        self.retain()
        self.archive_hash = '0' * 64
        self.assertEqual(64, self.stage().returncode)
        self.assertTrue(self.destination.is_dir())


if __name__ == '__main__':
    unittest.main()
