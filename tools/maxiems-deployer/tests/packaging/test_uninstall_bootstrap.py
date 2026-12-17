"""Run the real uninstaller in a rewritten disposable filesystem, never on host paths."""
import fcntl
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
UNINSTALLER = ROOT / 'release/uninstall.sh'
BOOTSTRAP = ROOT / 'remote/usr/local/libexec/maxiems-bootstrap-helper'


class UninstallBootstrapTest(unittest.TestCase):
    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory()
        self.addCleanup(self.scratch.cleanup)
        self.root = Path(self.scratch.name)
        self.fs = self.root / 'fs'
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.ps = self.root / 'processes'
        self.ps.write_text('')
        self.keyboard_processes = self.root / 'keyboard-processes'
        self.keyboard_processes.write_text('')
        self.actions = self.root / 'actions'
        for name, content in {
            'systemctl': 'printf "%s\\n" "$*" >> "$ACTIONS"\n',
            'nginx': 'exit 0\n',
            'ps': 'cat "$PROCESSES"\n',
            'stat': 'if [[ "$*" == "-c %u -- "* ]]; then echo "${FIXTURE_OWNER:-0}"; else /usr/bin/stat "$@"; fi\n',
            'id': '[[ "$*" == "-u admin" ]] && echo 1000\n',
            'pgrep': '''[[ "$1 $2 $3 $4" == "-u 1000 -f --" ]] || exit 2
awk '$1 == 1000 { sub(/^[^ ]+ /, ""); print }' "$KEYBOARD_PROCESSES" | grep -E -- "$5"
''',
            'pkill': '''[[ "$1 $2 $3 $4 $5" == "-TERM -u 1000 -f --" ]] || exit 2
awk -v pattern="$6" '$1 != 1000 {print; next} {cmd=$0; sub(/^[^ ]+ /, "", cmd); if (cmd !~ pattern) print}' "$KEYBOARD_PROCESSES" > "$KEYBOARD_PROCESSES.next"
mv "$KEYBOARD_PROCESSES.next" "$KEYBOARD_PROCESSES"
''',
        }.items():
            target = self.bin / name
            target.write_text('#!/usr/bin/env bash\n' + content)
            target.chmod(0o755)
        self.helper = self.path('/usr/local/libexec/maxiems-local-bootstrap-helper')
        self.helper.parent.mkdir(parents=True)
        self.retained = [self.path(p) for p in (
            '/var/lib/postgresql/fixture', '/var/lib/maxiems/shared/config/fixture',
            '/opt/maxiems/releases/retained/fixture', '/opt/maxiems/current-ui/fixture')]
        for p in self.retained:
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text('operator data\n')
        script = UNINSTALLER.read_text()
        script = script.replace('[[ ${EUID:-$(id -u)} == 0 ]]', '[[ 0 == 0 ]]')
        script = script.replace("pwd.getpwnam('admin').pw_uid", 'os.getuid()')
        script = script.replace("grp.getgrnam('openems').gr_gid", 'os.getgid()')
        script = script.replace('(0, openems, 0o770)', '(os.getuid(), openems, 0o770)')
        # Rootless fixture boundary: rewrite all managed absolute paths and the
        # one absolute systemctl call; production script gets no test override.
        script = script.replace('/usr/bin/systemctl', str(self.bin / 'systemctl'))
        for prefix in ('/etc/', '/home/', '/opt/', '/usr/local/', '/var/'):
            script = script.replace(prefix, str(self.fs) + prefix)
        self.script = self.root / 'uninstall.sh'
        self.script.write_text(script)
        self.env = dict(os.environ, PATH=f'{self.bin}:' + os.environ['PATH'],
                        PROCESSES=str(self.ps), ACTIONS=str(self.actions),
                        KEYBOARD_PROCESSES=str(self.keyboard_processes))

    def path(self, p):
        return self.fs / p.lstrip('/')

    def run_uninstall(self):
        return subprocess.run(['bash', str(self.script), 'local'], env=self.env,
                              text=True, capture_output=True, timeout=10)

    def assert_retained(self):
        for p in self.retained:
            self.assertEqual('operator data\n', p.read_text())

    def test_known_v44_helper_removed_and_installer_existing_helper_guard_passes(self):
        shutil.copy2(BOOTSTRAP, self.helper)
        self.helper.chmod(0o700)
        result = self.run_uninstall()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(self.helper.exists())
        # The exact precondition responsible for the user's reinstall failure.
        guard = next(line.strip() for line in (ROOT / 'release/install.sh').read_text().splitlines()
                     if 'Refusing existing local bootstrap helper:' in line)
        check = subprocess.run(['bash', '-ec', 'die() { exit 64; }; temporary_helper="$1"; ' + guard,
                                'bash', str(self.helper)], capture_output=True, text=True)
        self.assertEqual(0, check.returncode, check.stderr)
        self.assert_retained()

    def test_absent_helper_is_idempotent(self):
        for _ in range(2):
            result = self.run_uninstall()
            self.assertEqual(0, result.returncode, result.stderr)
        self.assert_retained()

    def test_unknown_helper_refused_before_mutation(self):
        self.helper.write_text('#!/bin/sh\necho custom\n')
        result = self.run_uninstall()
        self.assertEqual(65, result.returncode, result.stderr)
        self.assertIn('unknown MaxiEMS asset', result.stderr)
        self.assertTrue(self.helper.exists())
        self.assertFalse(self.actions.exists())
        self.assert_retained()

    def test_symlink_refused_without_touching_target(self):
        target = self.root / 'operator-helper'
        target.write_text('operator helper')
        self.helper.symlink_to(target)
        result = self.run_uninstall()
        self.assertEqual(65, result.returncode, result.stderr)
        self.assertTrue(self.helper.is_symlink())
        self.assertEqual('operator helper', target.read_text())
        self.assertFalse(self.actions.exists())

    def test_non_root_owned_helper_refused(self):
        shutil.copy2(BOOTSTRAP, self.helper)
        self.helper.chmod(0o700)
        self.env['FIXTURE_OWNER'] = '1000'
        result = self.run_uninstall()
        self.assertEqual(65, result.returncode, result.stderr)
        self.assertTrue(self.helper.exists())
        self.assertFalse(self.actions.exists())

    def test_active_deploy_refused_before_cleanup(self):
        shutil.copy2(BOOTSTRAP, self.helper)
        self.helper.chmod(0o700)
        for process in ('/home/admin/release/maxiems-deployer-arm64 deploy --host 127.0.0.1',
                        '/usr/local/bin/maxiems-deployer deploy --host remote',
                        '/usr/bin/bash /usr/local/libexec/maxiems-local-bootstrap-helper install-layout /tmp/example'):
            with self.subTest(process=process):
                self.ps.write_text(process + '\n')
                result = self.run_uninstall()
                self.assertEqual(65, result.returncode, result.stderr)
                self.assertIn('deployment', result.stderr.lower())
                self.assertTrue(self.helper.exists())
                self.assertFalse(self.actions.exists())
                self.assert_retained()

    def test_sibling_helper_supports_newer_known_release(self):
        content = '#!/bin/bash\n# future release owned helper\nexit 0\n'
        self.helper.write_text(content)
        self.helper.chmod(0o700)
        (self.root / 'maxiems-local-bootstrap-helper').write_text(content)
        result = self.run_uninstall()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(self.helper.exists())
        self.assert_retained()

    def keyboard_state(self):
        directory = self.path('/var/lib/maxiems/kbd')
        directory.mkdir()
        directory.chmod(0o770)
        fifo = directory / 'kbd-command'
        os.mkfifo(fifo)
        fifo.chmod(0o620)
        lock = directory / 'kbd-command.lock'
        lock.touch()
        return directory, fifo, lock

    def test_stops_only_managed_keyboard_processes_and_removes_owned_runtime(self):
        directory, _, _ = self.keyboard_state()
        helper_dir = self.path('/opt/maxiems/current/helpers')
        controller = helper_dir / 'maxiems-keyboard-controller'
        gesture = helper_dir / 'maxiems-keyboard-gesture'
        retained = f'0 {gesture}\n1000 bash /tmp/maxiems-keyboard-controller\n1000 {gesture} --other\n'
        self.keyboard_processes.write_text(
            f'1000 /usr/bin/bash {controller}\n1000 {gesture} --debug\n' + retained)
        result = self.run_uninstall()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(retained, self.keyboard_processes.read_text())
        self.assertFalse(directory.exists())
        self.assert_retained()

    def test_keeps_runtime_when_lock_is_held(self):
        directory, fifo, lock = self.keyboard_state()
        with lock.open() as fd:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            result = self.run_uninstall()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('Keeping unrecognized or busy keyboard state', result.stderr)
        self.assertTrue(directory.is_dir())
        self.assertTrue(fifo.is_fifo())
        self.assertTrue(lock.is_file())

    def test_keeps_unrecognized_keyboard_files(self):
        directory, fifo, lock = self.keyboard_state()
        operator = directory / 'operator-notes'
        operator.write_text('keep me')
        result = self.run_uninstall()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('keep me', operator.read_text())
        self.assertFalse(fifo.exists())
        self.assertFalse(lock.exists())

    def test_keeps_symlink_without_opening_target_as_keyboard_lock(self):
        directory, fifo, lock = self.keyboard_state()
        target = self.root / 'operator-file'
        target.write_text('keep me')
        lock.unlink()
        lock.symlink_to(target)
        result = self.run_uninstall()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(lock.is_symlink())
        self.assertTrue(fifo.is_fifo())
        self.assertEqual('keep me', target.read_text())

    def test_removes_managed_direct_sway_includes_and_keeps_operator_directives(self):
        config = self.path('/home/admin/.config/sway/config')
        config.parent.mkdir(parents=True)
        retained = b'include /etc/sway/config.d/*\ninclude ~/.config/sway/config.d/*.conf\r\nset $mod Mod4\n'
        config.write_bytes(retained + (
            f'include {config.parent}/config.d/maxiems-kiosk.conf # Managed\n'
            '  include ./config.d/maxiems-kiosk.conf\n'
            'include config.d/maxiems-kiosk.conf\n'
            'include ~/.config/sway/config.d/maxiems-kiosk.conf\n'
        ).encode())
        result = self.run_uninstall()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(retained, config.read_bytes())


if __name__ == '__main__':
    unittest.main()
