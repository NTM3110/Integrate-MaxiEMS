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
DEPLOY_OPERATIONS = ROOT / 'remote/usr/local/libexec/maxiems-deploy-ops'
# Recorded from remote/etc/sway/maxiems-kiosk.conf in the v0.0.46 payload.
V46_INCLUDE = """# MAXiEMS BMS kiosk: the system service discovers this Sway session safely.
output * dpms on
output * bg /opt/maxiems/current/remote/usr/share/maxiems/logoAT_1280x800.png fit #ffffff
output DSI-1 transform 270
input type:touch {
    calibration_matrix 0 -1 1 1 0 0
}
exec /usr/bin/env sh -c '[ ! -x /opt/maxiems/current/helpers/maxiems-keyboard-controller ] || exec /opt/maxiems/current/helpers/maxiems-keyboard-controller'
"""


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
        self.stub('swaybg', 'exit 0')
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
        self.common.write_text('''reload_managed_sway() { echo "reload-managed-sway" >> "$FIXTURE_LOG"; return "${RELOAD_EXIT:-0}"; }
require_root() { :; }
require_arg_count() { [[ "$1" == "$2" ]]; }
require_root_owned() { [[ -e "$1" && ! -L "$1" ]]; }
require_regular_no_symlink() { [[ -f "$1" && ! -L "$1" ]]; }
validate_release_id() { :; }
die() { echo "$*" >&2; exit 64; }
MAXIEMS_DEPLOY_LOCK="$FIXTURE_ROOT/lock"
MAXIEMS_DEPLOY_STATE="$FIXTURE_ROOT/transactions"
''')
        # Use the actual shared migration function with the fixture filesystem.
        shared = (ROOT / 'remote/usr/local/libexec/maxiems-helper-common').read_text()
        defaults = shared.split('configure_managed_sway_defaults() {', 1)[1].split('\nreload_managed_sway() {', 1)[0]
        with self.common.open('a') as stream:
            stream.write(self.rewrite('configure_managed_sway_defaults() {' + defaults))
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
        for name in ('id', 'stat', 'getent', 'install', 'chown', 'systemctl', 'systemd-analyze', 'swaybg', 'sway', 'who'):
            text = text.replace('/usr/bin/' + name, str(self.bin / name))
        return text.replace('/usr/sbin/usermod', str(self.bin / 'usermod'))

    def run_ops(self, *arguments):
        return subprocess.run(['bash', str(self.script), *arguments], env=self.env,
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
        self.assertIn('logoAT_1280x800.png fit #ffffff', self.include.read_text())
        self.assertIn('reload-managed-sway', self.log.read_text())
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
        self.assertIn('logoAT_1280x800.png fit #ffffff', self.include.read_text())
        self.assertIn('reload-managed-sway', self.log.read_text())

    def test_v46_include_upgrades_once_and_rollback_restores_it(self):
        self.require_success()
        old_include = self.rewrite(V46_INCLUDE)
        self.include.write_text(old_include)
        personal = self.config.read_text() + 'output * scale 1\n'
        self.config.write_text(personal)
        transaction = self.root / 'gesture-rollback'
        transaction.mkdir()
        functions = DEPLOY_OPERATIONS.read_text()

        def manage_snapshot(operation):
            step = functions.split(f'{operation}() {{', 1)[1].split('\n}\n', 1)[0]
            result = subprocess.run(['bash', '-ec',
                f'{operation}() {{{step}\n}}\n{operation} "$1" kiosk-sway-include "$2"',
                'bash', str(transaction), str(self.include)], capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)

        manage_snapshot('snapshot_path')
        self.log.write_text('')
        self.require_success()
        migrated = self.include.read_text()
        self.assertEqual(old_include, ''.join(
            line for line in migrated.splitlines(keepends=True) if 'maxiems-keyboard-gesture' not in line))
        gesture, = [line for line in migrated.splitlines() if 'maxiems-keyboard-gesture' in line]
        self.assertTrue(gesture.startswith('exec /usr/bin/env sh -c '))
        self.assertEqual(personal, self.config.read_text())
        self.assertNotIn('restart', self.log.read_text())
        updated_mtime = self.include.stat().st_mtime_ns
        self.require_success()
        self.assertEqual(updated_mtime, self.include.stat().st_mtime_ns)
        self.assertEqual(migrated, self.include.read_text())

        manage_snapshot('restore_path')
        self.assertEqual(old_include, self.include.read_text())
        self.assertEqual(personal, self.config.read_text())

    def test_upgrade_stock_include_uses_sanitized_defaults_without_touching_global_config(self):
        stock = self.root / 'etc/sway/config'
        stock.parent.mkdir(parents=True)
        original = 'bindsym Mod4+Return exec foot\noutput * bg /usr/share/backgrounds/sway/Sway_Wallpaper_Blue_1920x1080.png fill\ninclude config.d/*\n'
        stock.write_text(original)
        self.config.parent.mkdir(parents=True)
        self.config.write_text('include ' + str(stock) + '\n# User setting\n')
        self.require_success()
        defaults = stock.parent / 'maxiems-base.conf'
        self.assertEqual(original, stock.read_text())
        self.assertNotIn('Sway_Wallpaper', defaults.read_text())
        self.assertIn('bindsym Mod4+Return exec foot', defaults.read_text())
        self.assertIn('include config.d/*', defaults.read_text())
        self.assertIn('include ' + str(defaults), self.config.read_text())
        self.assertIn('# User setting', self.config.read_text())
        self.assertIn('logoAT_1280x800.png', self.include.read_text())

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

    def test_live_refresh_reloads_sway_then_restarts_unchanged_managed_service(self):
        self.require_success()
        self.log.write_text('')
        result = self.run_ops('--refresh')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['reload-managed-sway', 'systemctl restart maxiems-kiosk.service',
                          'systemctl is-active --quiet maxiems-kiosk.service'],
                         self.log.read_text().splitlines())
        self.assertIn('Managed Chromium kiosk service restarted', result.stdout)

    def test_live_refresh_refuses_extra_arguments_and_nonmatching_service(self):
        self.require_success()
        self.log.write_text('')
        self.assertNotEqual(0, self.run_ops('--refresh', 'nginx.service').returncode)
        self.assertEqual('', self.log.read_text())
        with self.unit.open('a') as content:
            content.write('\n# Changed outside the release\n')
        self.assertEqual(65, self.run_ops('--refresh').returncode)
        self.assertEqual('', self.log.read_text())

    def test_live_refresh_reports_sway_reload_failure_before_browser_restart(self):
        self.require_success()
        self.log.write_text('')
        self.env['RELOAD_EXIT'] = '66'
        self.assertEqual(66, self.run_ops('--refresh').returncode)
        self.assertEqual('reload-managed-sway\n', self.log.read_text())

    def test_missing_legacy_panel_wallpaper_is_migrated(self):
        self.config.parent.mkdir(parents=True)
        legacy = self.rewrite('output * bg /home/admin/logoAT_2.png fill\n')
        personal = self.rewrite('output HDMI-A-1 bg /home/admin/custom.png fill\n')
        self.config.write_text(legacy + personal)

        self.require_success()
        migrated = self.config.read_text()
        self.assertNotIn(legacy, migrated)
        self.assertIn(personal, migrated)
        self.assertIn('logoAT_1280x800.png fit #ffffff', self.include.read_text())
        self.require_success()
        self.assertEqual(migrated, self.config.read_text())

    def test_existing_legacy_panel_wallpaper_is_preserved(self):
        self.config.parent.mkdir(parents=True)
        (self.root / 'home/admin/logoAT_2.png').write_bytes(b'personal wallpaper')
        personal = self.rewrite('output * bg /home/admin/logoAT_2.png fill\n')
        self.config.write_text(personal)

        self.require_success()
        self.assertIn(personal, self.config.read_text())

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
