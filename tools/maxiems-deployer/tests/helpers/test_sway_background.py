"""Wallpaper delivery and safe live reload, using isolated sockets and commands."""
from pathlib import Path
import hashlib
import os
import socket
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
COMMON = ROOT / 'remote/usr/local/libexec/maxiems-helper-common'
DEPLOY = ROOT / 'remote/usr/local/libexec/maxiems-deploy-ops'


class SwayBackgroundTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.log = self.root / 'log'
        self.env = dict(os.environ, FIXTURE_LOG=str(self.log))
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.uid = str(os.getuid())
        self.runtime = self.root / 'runtime' / self.uid
        self.runtime.mkdir(parents=True)
        self.stub('id', 'echo ' + self.uid)
        self.stub('ps', 'test "${STALE:-0}" != 1 && echo sway')
        self.stub('runuser', 'shift 3; exec "$@"')
        self.stub('swaymsg', 'echo "$*" >> "$FIXTURE_LOG"; exit "${RELOAD_EXIT:-0}"')
        code = COMMON.read_text().split('reload_managed_sway() {', 1)[1]
        code = 'reload_managed_sway() {' + code
        for name in ('id', 'ps', 'swaymsg'):
            code = code.replace('/usr/bin/' + name, str(self.bin / name))
        code = code.replace('/usr/sbin/runuser', str(self.bin / 'runuser'))
        self.code = code.replace('/run/user/', str(self.root / 'runtime') + '/')

    def stub(self, name, body):
        path = self.bin / name
        path.write_text('#!/bin/bash\n' + body + '\n')
        path.chmod(0o755)

    def reload(self):
        return subprocess.run(['bash', '-ec', self.code + '\nreload_managed_sway'],
                              env=self.env, capture_output=True, text=True)

    def ipc(self, pid):
        path = self.runtime / ('sway-ipc.' + self.uid + '.' + str(pid) + '.sock')
        stream = socket.socket(socket.AF_UNIX)
        self.addCleanup(stream.close)
        stream.bind(str(path))
        return path

    def test_original_image_bytes_and_versioned_fit_configuration(self):
        image = ROOT / 'remote/usr/share/maxiems/logoAT_1280x800.png'
        self.assertEqual('d80d36f3764b4ee9986e95bf6fd61c23b006aa43382100403e7084cf177e3332',
                         hashlib.sha256(image.read_bytes()).hexdigest())
        config = (ROOT / 'remote/etc/sway/maxiems-kiosk.conf').read_text()
        self.assertIn('output * bg /opt/maxiems/current/remote/usr/share/maxiems/logoAT_1280x800.png fit #ffffff', config)

    def test_only_live_owned_nonsymlink_sway_sockets_reload(self):
        path = self.ipc(123)
        (self.runtime / ('sway-ipc.' + self.uid + '.456.sock')).symlink_to(path)
        result = self.reload()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('Reloaded the managed Sway configuration', result.stdout)
        self.assertEqual('--socket ' + str(path) + ' reload\n', self.log.read_text())
        self.log.unlink()
        self.env['STALE'] = '1'
        self.assertEqual(0, self.reload().returncode)
        self.assertFalse(self.log.exists())

    def test_missing_session_noop_and_failed_reload_reports_error(self):
        result = self.reload()
        self.assertEqual(0, result.returncode)
        self.assertIn('No active admin Sway session', result.stdout)
        self.assertFalse(self.log.exists())
        self.ipc(123)
        self.env['RELOAD_EXIT'] = '1'
        self.assertEqual(66, self.reload().returncode)

    def test_standalone_provisions_renderer_before_checking_binary(self):
        script = (ROOT / 'kiosk-only/install.sh').read_text()
        start = script.index('if [[ ! -x /usr/bin/sway ]] ||')
        end = script.index('\ninstall -d -m 0755 /opt/maxiems', start)
        block = script[start:end].replace('/usr/bin/sway', str(self.bin / 'sway'))
        block = block.replace('apt-get', str(self.bin / 'apt-get'))
        self.stub('apt-get', 'echo "$*" >> "$FIXTURE_LOG"; '
            'if [[ "$1" == install ]]; then touch "' + str(self.bin / 'sway') + '" "' + str(self.bin / 'swaybg') + '"; '
            'chmod +x "' + str(self.bin / 'sway') + '" "' + str(self.bin / 'swaybg') + '"; fi')
        asset = self.root / 'asset'
        (asset / 'etc/sway').mkdir(parents=True)
        config = asset / 'etc/sway/maxiems-kiosk.conf'
        for sway, background, wallpaper in [(False,False,True), (True,False,True), (True,True,True), (True,False,False)]:
            with self.subTest(sway=sway,background=background,wallpaper=wallpaper):
                for name, present in [('sway',sway),('swaybg',background)]:
                    path = self.bin / name
                    path.unlink(missing_ok=True)
                    if present: self.stub(name,'exit 0')
                self.log.unlink(missing_ok=True)
                config.write_text('logoAT_1280x800.png' if wallpaper else '# Legacy without background')
                result = subprocess.run(['bash','-ec','asset="$1"\n'+block,'bash',str(asset)],
                    env=self.env,capture_output=True,text=True)
                self.assertEqual(0,result.returncode,result.stderr)
                self.assertEqual(not sway or wallpaper and not background,self.log.exists())
                if self.log.exists(): self.assertIn('install -y sway swaybg',self.log.read_text())

    def test_rollback_reload_failure_does_not_interrupt_remaining_restore(self):
        script = DEPLOY.read_text()
        start = script.index('\tif [[ "$kiosk_managed" == true ]]; then\n\t\trestore_service')
        end = script.index('\n\tif [[ -f "$transaction/bootstrap-created"', start)
        block = script[start:end]
        code = '''restore_service() { :; }
restore_tty1_service() { :; }
reload_managed_sway() { return 66; }
kiosk_user_systemctl() { :; }
'''
        for managed in ('true', 'false'):
            result = subprocess.run(['bash', '-ec', code + '\nkiosk_managed=' + managed
                + '\ntransaction=/nonexistent-fixture\n' + block + '\necho remaining-restore'],
                executable='/bin/bash', capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn('remaining-restore', result.stdout)
            self.assertEqual(managed == 'true', 'Sway reload failed' in result.stderr)


if __name__ == '__main__':
    unittest.main()
