"""Exercise the real Sway defaults migration without touching host configuration."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
COMMON = ROOT / 'remote/usr/local/libexec/maxiems-helper-common'
DEPLOY = ROOT / 'remote/usr/local/libexec/maxiems-deploy-ops'


class SwayDefaultsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.directory = self.root / 'etc/sway'
        self.directory.mkdir(parents=True)
        self.stock = self.directory / 'config'
        self.base = self.directory / 'maxiems-base.conf'
        self.main = self.root / 'home/admin/.config/sway/config'
        self.main.parent.mkdir(parents=True)
        self.install = self.root / 'install'
        self.install.write_text('''#!/bin/bash
args=(); for arg in "$@"; do case "$arg" in --owner=*|--group=*) ;; *) args+=("$arg");; esac; done
exec /usr/bin/install "${args[@]}"
''')
        self.install.chmod(0o755)
        self.function = 'configure_managed_sway_defaults() {' + COMMON.read_text().split(
            'configure_managed_sway_defaults() {', 1)[1].split('\nreload_managed_sway() {', 1)[0]
        self.function = self.function.replace('/usr/bin/install', str(self.install))

    def migrate(self):
        return subprocess.run(['bash', '-ec', '''die() { echo "$*" >&2; exit 64; }
require_root_owned() { [[ -e "$1" && ! -L "$1" ]]; }
''' + self.function + '\nconfigure_managed_sway_defaults "$1" "$2" "$3" fixture',
            'bash', str(self.main), str(self.stock), str(self.base)], text=True, capture_output=True)

    def test_stock_reference_removed_keybindings_relative_includes_and_custom_background_kept(self):
        original = '''set $mod Mod4
bindsym $mod+Return exec foot
output * bg /usr/share/backgrounds/sway/Sway_Wallpaper_Blue_1920x1080.png fill
include config.d/*
output HDMI-A-1 bg /home/admin/custom.png fit
output * bg /home/admin/personal.png fill
'''
        self.stock.write_text(original)
        self.main.write_text('include ' + str(self.stock) + '\n# Keep my setting\noutput * scale 1\n')
        result = self.migrate()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(original, self.stock.read_text())
        self.assertNotIn('Sway_Wallpaper', self.base.read_text())
        for line in original.splitlines():
            if 'Sway_Wallpaper' not in line:
                self.assertIn(line, self.base.read_text())
        self.assertEqual(self.stock.parent, self.base.parent)
        self.assertEqual('include ' + str(self.base) + '\n# Keep my setting\noutput * scale 1\n', self.main.read_text())

    def test_quoted_stock_image_and_crlf_include_are_migrated_without_reformatting_other_lines(self):
        self.stock.write_text('  output "*" background "/usr/share/backgrounds/sway/Sway_Wallpaper_Blue_800x600.png" fill # stock\n')
        self.main.write_bytes(('  include "' + str(self.stock) + '" # defaults\r\n# keep\r\n').encode())
        result = self.migrate()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn('Sway_Wallpaper', self.base.read_text())
        self.assertEqual(('  include ' + str(self.base) + ' # defaults\r\n# keep\r\n').encode(), self.main.read_bytes())

    def test_stock_updates_refresh_defaults_but_healthy_reapply_does_not_rewrite(self):
        self.stock.write_text('set $mod Mod4\n')
        self.assertEqual(0, self.migrate().returncode)
        before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (self.base, self.main)}
        self.assertEqual(0, self.migrate().returncode)
        self.assertEqual(before, {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in before})
        self.stock.write_text('set $mod Mod1\ninclude config.d/*\n')
        self.assertEqual(0, self.migrate().returncode)
        self.assertIn('set $mod Mod1', self.base.read_text())
        self.assertEqual(before[self.main], (self.main.read_bytes(), self.main.stat().st_mtime_ns))
        self.assertFalse(list(self.directory.glob('*.tmp.*')))

    def test_custom_main_config_without_stock_include_is_unchanged(self):
        self.stock.write_text('output * bg /usr/share/backgrounds/sway/Sway_Wallpaper_Blue_1920x1080.png fill\n')
        custom = b'# My config\r\noutput * bg /home/admin/custom.png fit\r\n'
        self.main.write_bytes(custom)
        self.assertEqual(0, self.migrate().returncode)
        self.assertEqual(custom, self.main.read_bytes())

    def test_unknown_defaults_or_symlink_are_rejected_before_changes(self):
        self.stock.write_text('set $mod Mod4\n')
        self.main.write_text('include ' + str(self.stock) + '\n')
        original = self.main.read_bytes()
        self.base.write_text('# operator file\n')
        self.assertNotEqual(0, self.migrate().returncode)
        self.assertEqual(original, self.main.read_bytes())
        self.assertEqual('# operator file\n', self.base.read_text())
        self.base.unlink()
        self.base.symlink_to(self.stock)
        self.assertNotEqual(0, self.migrate().returncode)
        self.assertEqual(original, self.main.read_bytes())

    def test_real_snapshot_restore_recovers_or_removes_managed_defaults(self):
        code = DEPLOY.read_text()
        functions = ''
        for name in ('snapshot_path', 'restore_path'):
            functions += name + '() {' + code.split(name + '() {', 1)[1].split('\n}', 1)[0] + '\n}\n'
        transaction = self.root / 'transaction'
        transaction.mkdir()
        for existing in (False, True):
            with self.subTest(existing=existing):
                for path in transaction.iterdir(): path.unlink()
                self.base.unlink(missing_ok=True)
                if existing: self.base.write_text('old managed defaults\n')
                result = subprocess.run(['bash', '-ec', functions + '''
snapshot_path "$1" kiosk-sway-defaults "$2"
printf 'new managed defaults\n' > "$2"
restore_path "$1" kiosk-sway-defaults "$2"
''', 'bash', str(transaction), str(self.base)], capture_output=True, text=True)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(existing, self.base.exists())
                if existing: self.assertEqual('old managed defaults\n', self.base.read_text())

    def test_uninstall_accepts_current_wallpaper_but_keeps_sanitized_defaults_include(self):
        script = (ROOT / 'release/uninstall.sh').read_text()
        start = script.index('if [[ -e $sway_include || -L $sway_include ]]; then')
        end = script.index('\nregular_or_absent "$sway_config"', start)
        include = self.root / 'kiosk.conf'
        include.write_bytes((ROOT / 'remote/etc/sway/maxiems-kiosk.conf').read_bytes())
        code = '''refuse() { exit 65; }
regular_or_absent() { [[ -f "$1" && ! -L "$1" ]]; }
sway_include="$1"
'''
        result = subprocess.run(['bash', '-ec', code + script[start:end], 'bash', str(include)], capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        include.write_text(include.read_text() + 'output * bg /home/admin/custom.png fit\n')
        self.assertEqual(65, subprocess.run(['bash', '-ec', code + script[start:end], 'bash', str(include)]).returncode)
        start = script.index('if [[ -f $sway_config ]]; then')
        end = script.index('\n# Keep operator packages', start)
        self.base.write_text('sanitized defaults\n')
        self.main.write_text('include ' + str(self.base) + '\ninclude ~/.config/sway/config.d/maxiems-kiosk.conf\n')
        result = subprocess.run(['bash', '-ec', 'sway_config="$1"\n' + script[start:end], 'bash', str(self.main)], capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('include ' + str(self.base) + '\n', self.main.read_text())
        self.assertEqual('sanitized defaults\n', self.base.read_text())


if __name__ == '__main__':
    unittest.main()
