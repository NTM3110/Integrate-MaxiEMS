"""Xác minh đổi hash quản trị và rollback bằng fixture, không sửa target thật."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
OPS = (ROOT / 'remote/usr/local/libexec/maxiems-deploy-ops').read_text()


def function(name):
    start = OPS.index(name + '() {')
    return OPS[start:OPS.index('\n}\n', start) + 2]


class ManagementPasswordRotationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.config = self.root / 'maxiems/shared/config/Core/User.config'
        self.config.parent.mkdir(parents=True)
        self.original = ('service.pid="Core.User"\nadminPassword="oldhash\\="\nadminSalt="oldsalt\\="\n'
                         'installerPassword="keep-installer"\nownerPassword="keep-owner"\n'
                         'guestPassword="keep-guest"\nusers=["custom-user"]\ncustom.setting="operator"\n')
        self.config.write_text(self.original)
        self.incoming = self.root / 'validated.config'
        self.incoming.write_text('adminPassword="newhash\\="\nadminSalt="newsalt\\="\nusers=""\n')
        self.lock = self.root / 'lock'
        self.lock.mkdir()
        (self.lock / 'id').write_text('20261026000000-0123456789ab')
        self.transaction = self.root / 'transaction'
        self.transaction.mkdir()
        (self.transaction / 'status').write_text('activated')
        self.systemctl = self.root / 'systemctl'
        self.systemctl.write_text('#!/bin/sh\n[ "$1" = is-active ] && exit 3\nexit 0\n')
        self.systemctl.chmod(0o755)
        self.script = '\n'.join([
            'set -euo pipefail',
            'die() { echo "$1" >&2; exit 64; }',
            'validate_release_id() { [[ "$1" = 20261026000000-0123456789ab ]]; }',
            'active_transaction_is() { true; }',
            'require_regular_no_symlink() { [[ -f "$1" && ! -L "$1" ]] || die unsafe; }',
            'transaction_dir() { printf "%s" "$TEST_TRANSACTION"; }',
            function('snapshot_path'), function('restore_path'), function('rotate_administrator_config'),
        ]).replace('/var/lib/maxiems', str(self.root / 'maxiems'))
        self.script = self.script.replace('/usr/bin/systemctl', str(self.systemctl))
        self.script = self.script.replace('/usr/bin/chown openems:openems', '/usr/bin/true')
        self.prefix = ('MAXIEMS_DEPLOY_LOCK="$1"\nTEST_TRANSACTION="$2"\n')

    def run_script(self, action):
        return subprocess.run(['bash', '-c', self.script + '\n' + self.prefix + action, 'fixture',
                               str(self.lock), str(self.transaction), str(self.incoming)],
                              text=True, capture_output=True, check=False)

    def test_rotation_preserves_nonadministrator_settings_and_snapshots_original(self):
        result = self.run_script('rotate_administrator_config "$3"')
        self.assertEqual(0, result.returncode, result.stderr)
        expected = self.original.replace('oldhash', 'newhash').replace('oldsalt', 'newsalt')
        self.assertEqual(expected, self.config.read_text())
        self.assertEqual(self.original, (self.transaction / 'openems-management-user.backup').read_text())
        self.assertEqual(0o640, self.config.stat().st_mode & 0o777)
        self.incoming.write_text('adminPassword="second\\="\nadminSalt="second-salt\\="\n')
        self.assertEqual(0, self.run_script('rotate_administrator_config "$3"').returncode)
        self.assertEqual(self.original, (self.transaction / 'openems-management-user.backup').read_text())

    def test_rollback_restores_original_byte_for_byte(self):
        self.assertEqual(0, self.run_script('rotate_administrator_config "$3"').returncode)
        start = OPS.index('\tif [[ -f "$transaction/openems-management-user.present" ]]; then', OPS.index('abort_transaction()'))
        # The second matching block performs restoration after the initial stop guard.
        start = OPS.index('\tif [[ -f "$transaction/openems-management-user.present" ]]; then', start + 1)
        snippet = OPS[start:OPS.index('\n\tfi', start) + len('\n\tfi')]
        snippet = snippet.replace('/var/lib/maxiems', str(self.root / 'maxiems'))
        result = self.run_script('transaction="$TEST_TRANSACTION"\n' + snippet)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(self.original.encode(), self.config.read_bytes())

    def test_duplicate_hash_or_missing_transaction_or_active_edge_rejected(self):
        self.config.write_text(self.original + 'adminPassword="duplicate"\n')
        self.assertNotEqual(0, self.run_script('rotate_administrator_config "$3"').returncode)
        self.assertFalse((self.transaction / 'openems-management-user.present').exists())
        self.config.write_text(self.original)
        (self.lock / 'id').unlink()
        self.assertNotEqual(0, self.run_script('rotate_administrator_config "$3"').returncode)
        (self.lock / 'id').write_text('20261026000000-0123456789ab')
        self.systemctl.write_text('#!/bin/sh\nexit 0\n')
        self.assertNotEqual(0, self.run_script('rotate_administrator_config "$3"').returncode)
        self.assertEqual(self.original, self.config.read_text())

    def test_rollback_does_not_continue_if_edge_cannot_be_stopped(self):
        self.assertEqual(0, self.run_script('rotate_administrator_config "$3"').returncode)
        modified = self.config.read_bytes()
        self.systemctl.write_text('#!/bin/sh\nexit 1\n')
        start = OPS.index('\tif [[ -f "$transaction/openems-management-user.present" ]]; then', OPS.index('abort_transaction()'))
        guard = OPS[start:OPS.index('\n\tfi', start) + len('\n\tfi')]
        guard = guard.replace('/usr/bin/systemctl', str(self.systemctl))
        result = self.run_script('transaction="$TEST_TRANSACTION"\n' + guard + '\nexit 0')
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(modified, self.config.read_bytes())
