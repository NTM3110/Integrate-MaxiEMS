"""Managed kiosk dùng bởi auto: chạy helper thật với cây file và systemd giả."""
from pathlib import Path
import os
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
OPERATIONS = ROOT / 'remote/usr/local/libexec/maxiems-kiosk-ops'


class AutoKioskFixtureTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.log = self.root / 'commands'
        self.env = dict(os.environ, FIXTURE_ROOT=str(self.root), FIXTURE_LOG=str(self.log))
        self.source = self.root / 'opt/maxiems/current/remote'
        shutil.copytree(ROOT / 'remote', self.source)
        self.stub('id', 'case "$*" in "-gn admin") echo admin;; "-u admin") echo 1000;; *) echo 0;; esac')
        self.stub('stat', 'case "$2" in '
                  '"%U:%G") case "$3" in */kbd) echo root:openems;; *) echo root:root;; esac;; '
                  '"%U") case "$3" in */home/admin) echo admin;; *) echo root;; esac;; '
                  '*) exec /usr/bin/stat "$@";; esac')
        self.stub('getent', 'echo "admin:x:1000:1000::$FIXTURE_ROOT/home/admin:/bin/bash"')
        self.stub('install', 'args=(); for arg in "$@"; do case "$arg" in --owner=*|--group=*) ;; *) args+=("$arg");; esac; done; '
                  'echo "install $*" >> "$FIXTURE_LOG"; exec /usr/bin/install "${args[@]}"')
        self.stub('chown', 'exit 0')
        self.stub('usermod', 'echo "usermod $*" >> "$FIXTURE_LOG"')
        self.stub('systemd-analyze', 'exit 0')
        self.stub('sway', 'echo "sway version 1.9"')
        self.stub('prerequisite', 'test "$1" = --check-chromium')
        self.stub('who', 'exit 0')
        self.stub('systemctl', '''echo "systemctl $*" >> "$FIXTURE_LOG"
case "$1" in
 enable)
  touch "$FIXTURE_ROOT/enabled-${2}"
  if [[ "$2" == maxiems-kiosk.service ]]; then
   mkdir -p "$FIXTURE_ROOT/etc/systemd/system/multi-user.target.wants"
   ln -sfn "$FIXTURE_ROOT/etc/systemd/system/maxiems-kiosk.service" "$FIXTURE_ROOT/etc/systemd/system/multi-user.target.wants/maxiems-kiosk.service"
  fi;;
 is-enabled) test -f "$FIXTURE_ROOT/enabled-${3}";;
 is-active) test -f "$FIXTURE_ROOT/active-${3}";;
 start|restart) touch "$FIXTURE_ROOT/active-${2}";;
 *) exit 0;;
esac''')
        self.common = self.root / 'common'
        self.common.write_text('''require_root() { :; }
require_arg_count() { [[ "$1" == "$2" ]]; }
require_root_owned() { [[ -e "$1" && ! -L "$1" ]]; }
require_regular_no_symlink() { [[ -f "$1" && ! -L "$1" ]]; }
validate_release_id() { :; }
die() { echo "$*" >&2; exit 64; }
MAXIEMS_DEPLOY_LOCK="$FIXTURE_ROOT/lock"
MAXIEMS_DEPLOY_STATE="$FIXTURE_ROOT/transactions"
''')
        self.script = self.root / 'kiosk-ops'
        self.script.write_text(self.rewrite(OPERATIONS.read_text()))
        # Transform payload references in fixture assets to the same isolated tree.
        for path in self.source.rglob('*'):
            if path.is_file():
                try:
                    content = path.read_text()
                except UnicodeDecodeError:
                    continue
                path.write_text(self.rewrite(content))
        for directory in ('etc/systemd/system', 'etc/profile.d', 'home/admin', 'opt/maxiems/current/helpers'):
            (self.root / directory).mkdir(parents=True, exist_ok=True)
        for helper in ('maxiems-keyboard-controller', 'wvkbd-mobintl'):
            path = self.root / 'opt/maxiems/current/helpers' / helper
            path.write_text('#!/bin/sh\nexit 0\n')
            path.chmod(0o755)
        self.config = self.root / 'home/admin/.config/sway/config'
        self.include = self.root / 'home/admin/.config/sway/config.d/maxiems-kiosk.conf'
        self.unit = self.root / 'etc/systemd/system/maxiems-kiosk.service'
        self.getty = self.root / 'etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf'
        self.profile = self.root / 'etc/profile.d/90-maxiems-kiosk-sway.sh'

    def stub(self, name, body):
        path = self.bin / name
        path.write_text('#!/bin/bash\nset -e\n' + body + '\n')
        path.chmod(0o755)

    def rewrite(self, text):
        for prefix in ('/opt/maxiems', '/home/admin', '/etc/', '/run/user', '/var/lib/maxiems'):
            target = str(self.root) + prefix
            text = re.sub(r"(?<![A-Za-z0-9_$])" + re.escape(prefix), lambda _: target, text)
        text = text.replace('/usr/local/libexec/maxiems-helper-common', str(self.common))
        text = text.replace('/usr/local/libexec/maxiems-prerequisite-ops', str(self.bin / 'prerequisite'))
        for name in ('id', 'stat', 'getent', 'install', 'chown', 'systemctl', 'systemd-analyze', 'sway', 'who'):
            text = text.replace('/usr/bin/' + name, str(self.bin / name))
        return text.replace('/usr/sbin/usermod', str(self.bin / 'usermod'))

    def run_ops(self):
        return subprocess.run(['bash', str(self.script)], env=self.env,
                              capture_output=True, text=True, check=False)

    def require_success(self):
        result = self.run_ops()
        self.assertEqual(0, result.returncode, result.stderr)
        return result

    def test_fresh_install_and_healthy_reapply_do_not_rewrite_or_restart(self):
        self.require_success()
        assets = (self.unit, self.getty, self.profile, self.config, self.include)
        before = {path: (path.read_bytes(), path.stat().st_mtime_ns) for path in assets}
        self.assertIn('calibration_matrix 0 -1 1 1 0 0', self.include.read_text())
        self.log.write_text('')
        self.require_success()
        self.assertEqual(before, {path: (path.read_bytes(), path.stat().st_mtime_ns) for path in assets})
        self.assertNotIn('restart maxiems-kiosk.service', self.log.read_text())
        self.assertNotIn('restart getty@tty1.service', self.log.read_text())
        self.assertEqual(1, self.config.read_text().count('include ~/.config/sway/config.d/maxiems-kiosk.conf'))

    def test_partial_install_repairs_missing_autologin_include_and_profile(self):
        self.require_success()
        for path in (self.getty, self.include, self.profile):
            path.unlink()
        self.log.write_text('')
        self.require_success()
        for path in (self.getty, self.include, self.profile):
            self.assertTrue(path.is_file())
        self.assertNotIn('restart maxiems-kiosk.service', self.log.read_text())
        self.assertIn('calibration_matrix 0 -1 1 1 0 0', self.include.read_text())

    def test_missing_unit_is_repaired_and_service_restarted_once(self):
        self.require_success()
        self.unit.unlink()
        self.log.write_text('')
        self.require_success()
        self.assertTrue(self.unit.is_file())
        self.assertEqual(1, self.log.read_text().count('restart maxiems-kiosk.service'))
        self.log.write_text('')
        self.require_success()
        self.assertNotIn('restart maxiems-kiosk.service', self.log.read_text())

    def test_unknown_include_is_not_replaced(self):
        self.include.parent.mkdir(parents=True)
        unknown = 'exec /operator/custom-kiosk\n'
        self.include.write_text(unknown)
        result = self.run_ops()
        self.assertEqual(65, result.returncode)
        self.assertIn('Unknown Sway kiosk include', result.stderr)
        self.assertEqual(unknown, self.include.read_text())
        self.assertFalse(self.unit.exists())

    def test_unknown_system_unit_is_not_replaced(self):
        self.unit.write_text('[Service]\nExecStart=/custom/browser\n')
        result = self.run_ops()
        self.assertEqual(65, result.returncode)
        self.assertIn('Unknown kiosk system unit', result.stderr)
        self.assertEqual('[Service]\nExecStart=/custom/browser\n', self.unit.read_text())
        self.assertFalse(self.getty.exists())

    def test_symlink_unit_is_not_followed(self):
        target = self.root / 'operator-unit'
        target.write_text('operator data')
        self.unit.symlink_to(target)
        result = self.run_ops()
        self.assertEqual(65, result.returncode)
        self.assertIn('symbolic link', result.stderr)
        self.assertEqual('operator data', target.read_text())

    def test_personal_sway_config_is_preserved(self):
        self.config.parent.mkdir(parents=True)
        personal = '# Personal config\noutput * scale 1\n'
        self.config.write_text(personal)
        self.require_success()
        self.assertTrue(self.config.read_text().startswith(personal))


if __name__ == '__main__':
    unittest.main()
