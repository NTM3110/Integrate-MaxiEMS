"""Cài Sway tùy chọn: fixture apt/dpkg, không sửa package hay service thật."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'remote/usr/local/libexec/maxiems-prerequisite-ops'


class OptionalSwayTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.cache = self.root / 'cache'
        self.cache.mkdir()
        (self.cache / 'fixture.deb').touch()
        self.log = self.root / 'commands'
        self.env = dict(os.environ, FIXTURE_LOG=str(self.log))
        self.stub('id', 'echo 0')
        self.stub('dpkg-query', 'if [ "${INSTALLED:-0}" = 1 ]; then echo "install ok installed"; else exit 1; fi')
        self.stub('python3', 'cat >/dev/null')
        self.stub('mkdir', 'exit 0')
        self.stub('apt-get', 'echo "$*" >> "$FIXTURE_LOG"; exit "${APT_EXIT:-0}"')
        self.stub('systemctl', 'echo "systemctl $*" >> "$FIXTURE_LOG"')
        self.stub('nginx', 'exit 0')
        self.stub('java', 'echo "openjdk version 21.0.1"')
        self.stub('sway', 'exit \"${SWAY_EXIT:-0}\"')
        for name in ('swaybg', 'Xwayland', 'psql', 'nmcli', 'jq', 'unzip', 'curl'):
            self.stub(name, 'exit 0')
        script = SCRIPT.read_text().replace('/var/lib/maxiems/state/offline-packages', str(self.cache))
        for name in ('id', 'dpkg-query', 'python3', 'mkdir', 'apt-get', 'systemctl',
                     'java', 'sway', 'swaybg', 'Xwayland', 'psql', 'nmcli', 'jq', 'unzip', 'curl'):
            script = script.replace('/usr/bin/' + name, str(self.bin / name))
        script = script.replace('/usr/sbin/nginx', str(self.bin / 'nginx'))
        self.script = self.root / 'ops'
        self.script.write_text(script)

    def stub(self, name, body):
        path = self.bin / name
        path.write_text('#!/bin/sh\n' + body + '\n')
        path.chmod(0o755)

    def run_ops(self, *args):
        return subprocess.run(['bash', str(self.script), *args], env=self.env,
                              capture_output=True, text=True, check=False)

    def test_opt_in_only_installs_fixed_sway_dependency_set(self):
        result = self.run_ops('--install-sway')
        self.assertEqual(0, result.returncode, result.stderr)
        commands = self.log.read_text()
        self.assertIn('install sway swaybg xwayland dbus-user-session fonts-dejavu-core', commands)
        self.assertIn('Dir::Etc::sourceparts=-', commands)
        self.assertNotIn('systemctl', commands)
        self.assertNotIn('chromium', commands)

    def test_default_does_not_install_sway(self):
        result = self.run_ops()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn('install sway', self.log.read_text())

    def test_installed_dependencies_skip_apt_and_missing_cache(self):
        self.env['INSTALLED'] = '1'
        (self.cache / 'fixture.deb').unlink()
        result = self.run_ops('--install-sway')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(self.log.exists())

    def test_installed_but_nonfunctional_sway_is_not_treated_as_ready(self):
        self.env.update(INSTALLED='1', SWAY_EXIT='42')
        result = self.run_ops('--install-sway')
        self.assertEqual(66, result.returncode)
        self.assertIn('not usable', result.stderr)
        self.assertIn('install sway', self.log.read_text())

    def test_apt_failure_stops_instead_of_enabling_services(self):
        self.env['APT_EXIT'] = '42'
        self.assertNotEqual(0, self.run_ops('--install-sway').returncode)
        self.assertNotIn('systemctl', self.log.read_text())

    def test_missing_offline_packages_and_unknown_arguments_are_rejected(self):
        (self.cache / 'fixture.deb').unlink()
        self.assertEqual(66, self.run_ops('--install-sway').returncode)
        self.assertEqual(64, self.run_ops('--other').returncode)
        self.assertEqual(64, self.run_ops('--install-sway', 'extra').returncode)
        self.assertFalse(self.log.exists())

    def test_progress_tracks_real_backend_tasks_and_stops_on_failure(self):
        result = self.run_ops()
        records = [line for line in result.stderr.splitlines() if line.startswith('MAXIEMS_PROGRESS_V1|')]
        self.assertEqual([f'MAXIEMS_PROGRESS_V1|{task}|{status}'
                          for task in ('offline-cache', 'backend-packages', 'backend-verify', 'backend-services')
                          for status in ('Running', 'Passed')], records)
        self.env['APT_EXIT'] = '42'
        failed = self.run_ops()
        self.assertIn('MAXIEMS_PROGRESS_V1|offline-cache|Failed', failed.stderr)
        self.assertNotIn('MAXIEMS_PROGRESS_V1|backend-packages|Running', failed.stderr)

    def test_ready_sway_reports_skipped_install_tasks(self):
        self.env['INSTALLED'] = '1'
        result = self.run_ops('--install-sway')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('MAXIEMS_PROGRESS_V1|sway-check|Passed', result.stderr)
        self.assertIn('MAXIEMS_PROGRESS_V1|sway-packages|Skipped', result.stderr)
        self.assertNotIn('MAXIEMS_PROGRESS_V1|sway-packages|Running', result.stderr)


if __name__ == '__main__':
    unittest.main()
