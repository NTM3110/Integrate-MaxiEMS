"""Chromium opt-in: toàn bộ apt/snap/systemd/browser dùng fixture, không cài OS thật."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / 'remote/usr/local/libexec/maxiems-prerequisite-ops'


class OptionalChromiumTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.snap_dir = self.root / 'snap'
        self.snap_dir.mkdir()
        self.cache = self.root / 'cache'
        self.cache.mkdir()
        (self.cache / 'snapd.deb').touch()
        self.log = self.root / 'commands'
        self.state = self.root / 'installed'
        self.env = dict(os.environ, FIXTURE_LOG=str(self.log), FIXTURE_STATE=str(self.state),
                        FIXTURE_BIN=str(self.bin))
        self.stub('id', 'echo 0')
        self.stub('Xwayland', 'exit 0')
        self.stub('dpkg-query', 'if [ \"${RUNTIME_INSTALLED:-1}\" = 1 ]; then echo \"install ok installed\"; else exit 1; fi')
        self.stub('getent', 'exit "${ADMIN_EXISTS:-1}"')
        self.stub('runuser', 'echo "runuser $*" >> "$FIXTURE_LOG"; shift 3; exec "$@"')
        self.stub('timeout', 'echo "timeout $*" >> "$FIXTURE_LOG"; shift 2; exec "$@"')
        self.stub('python3', 'cat >/dev/null')
        self.stub('mkdir', 'exit 0')
        self.stub('systemctl', 'echo "systemctl $*" >> "$FIXTURE_LOG"; exit "${SYSTEMD_EXIT:-0}"')
        self.stub('apt-get', 'echo "apt $*" >> "$FIXTURE_LOG"; '
                  'if [ "${APT_EXIT:-0}" != 0 ]; then exit "$APT_EXIT"; fi; '
                  'case "$*" in *"install "*) test "${APT_INSTALL_EXIT:-0}" = 0 || exit "$APT_INSTALL_EXIT";; esac; '
                  'case "$*" in *"install snapd"*) cp "$FIXTURE_BIN/snap-template" "$FIXTURE_BIN/snap";; esac')
        self.stub('chromium', 'if [ "${NATIVE_READY:-0}" = 1 ]; then echo "Chromium 123.0"; '
                  'else echo "Chromium requires snap"; exit 1; fi')
        self.stub('chromium-browser', 'echo "Please install the chromium snap"; exit 0')
        self.stub('snap-template', 'echo "snap $*" >> "$FIXTURE_LOG"; '
                  'case "$1" in '
                  'list) test -f "$FIXTURE_STATE";; '
                  'wait) exit "${SEED_EXIT:-0}";; '
                  'install) test "${SNAP_EXIT:-0}" = 0 || exit "$SNAP_EXIT"; touch "$FIXTURE_STATE";; '
                  '*) exit 64;; esac')
        snap_launcher = self.snap_dir / 'chromium'
        snap_launcher.write_text('#!/bin/sh\nif [ -f "$FIXTURE_STATE" ] && [ "${SNAP_USABLE:-1}" = 1 ]; '
                                 'then echo "Chromium 123.0"; else exit 1; fi\n')
        snap_launcher.chmod(0o755)
        script = SOURCE.read_text().replace('/var/lib/maxiems/state/offline-packages', str(self.cache))
        # Replace longer path first so chromium-browser does not alias chromium.
        for name in ('chromium-browser', 'chromium', 'id', 'getent', 'timeout', 'python3',
                     'mkdir', 'systemctl', 'apt-get', 'snap', 'dpkg-query', 'Xwayland'):
            script = script.replace('/usr/bin/' + name, str(self.bin / name))
        script = script.replace('/usr/sbin/runuser', str(self.bin / 'runuser'))
        script = script.replace('/snap/bin/chromium', str(snap_launcher))
        self.script = self.root / 'ops'
        self.script.write_text(script)

    def stub(self, name, body):
        path = self.bin / name
        path.write_text('#!/bin/sh\n' + body + '\n')
        path.chmod(0o755)

    def enable_snap(self):
        (self.bin / 'snap').write_bytes((self.bin / 'snap-template').read_bytes())
        (self.bin / 'snap').chmod(0o755)

    def run_ops(self, *args):
        return subprocess.run(['bash', str(self.script), *args], env=self.env,
                              capture_output=True, text=True, check=False)

    def commands(self):
        return self.log.read_text() if self.log.exists() else ''

    def test_missing_snapd_uses_target_online_apt_then_stable_snap_store(self):
        result = self.run_ops('--install-chromium')
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self.commands()
        self.assertNotIn('Dir::Etc::sourceparts=-', calls)
        self.assertNotIn('offline.list', calls)
        self.assertIn('APT::Update::Error-Mode=any update', calls)
        self.assertIn('300s', calls)
        self.assertIn('install snapd', calls)
        self.assertIn('systemctl enable --now snapd.socket', calls)
        self.assertIn('snap wait system seed.loaded', calls)
        self.assertIn('600s', calls)
        self.assertIn('snap install chromium --channel=stable', calls)
        self.assertNotIn('refresh', calls)

    def test_usable_native_skips_install_even_without_offline_cache(self):
        self.env['NATIVE_READY'] = '1'
        (self.cache / 'snapd.deb').unlink()
        result = self.run_ops('--install-chromium')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn('apt ', self.commands())
        self.assertNotIn('snap ', self.commands())

    def test_installed_snap_skips_install_and_does_not_refresh(self):
        self.enable_snap()
        self.state.touch()
        result = self.run_ops('--install-chromium')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn('snap install', self.commands())
        self.assertNotIn('apt ', self.commands())

    def test_existing_snap_provisions_missing_xwayland_session_without_sway(self):
        self.enable_snap()
        self.state.touch()
        self.env['RUNTIME_INSTALLED'] = '0'
        result = self.run_ops('--install-chromium')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('install xwayland dbus-user-session', self.commands())
        self.assertNotIn('install sway', self.commands())
        self.assertNotIn('snap install', self.commands())

    def test_orphan_transition_wrapper_is_not_a_browser(self):
        result = self.run_ops('--check-chromium')
        self.assertNotEqual(0, result.returncode)
        result = self.run_ops('--install-chromium')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('snap install chromium', self.commands())

    def test_snap_and_native_selection_matches_supervisor_runtime(self):
        self.enable_snap()
        self.state.touch()
        self.env.update(NATIVE_READY='1', RUNTIME_INSTALLED='0')
        result = self.run_ops('--install-chromium')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('install xwayland dbus-user-session', self.commands())
        self.assertNotIn('snap install', self.commands())

    def test_snap_backed_wrapper_is_not_misclassified_as_native(self):
        self.stub('chromium-browser', '# ' + str(self.snap_dir / 'chromium') + '\necho "Chromium 123.0"')
        self.assertNotEqual(0, self.run_ops('--check-chromium').returncode)

    def test_online_apt_install_failure_stops_before_snap(self):
        self.env['APT_INSTALL_EXIT'] = '42'
        result = self.run_ops('--install-chromium')
        self.assertEqual(66, result.returncode)
        self.assertIn('Cannot install Chromium prerequisites', result.stderr)
        self.assertNotIn('snap install', self.commands())

    def test_online_apt_failure_never_contacts_snap_store(self):
        self.env['APT_EXIT'] = '42'
        result = self.run_ops('--install-chromium')
        self.assertEqual(66, result.returncode)
        self.assertIn('target APT repositories', result.stderr)
        self.assertNotIn('snap install', self.commands())

    def test_version_runs_under_fixed_admin_if_account_exists(self):
        self.env.update(ADMIN_EXISTS='0', NATIVE_READY='1')
        self.assertEqual(0, self.run_ops('--check-chromium').returncode)
        self.assertIn('runuser -u admin --', self.commands())

    def test_installed_but_unusable_snap_fails_without_refresh_or_reinstall(self):
        self.enable_snap()
        self.state.touch()
        self.env['SNAP_USABLE'] = '0'
        result = self.run_ops('--install-chromium')
        self.assertEqual(66, result.returncode)
        self.assertIn('not usable', result.stderr)
        self.assertNotIn('snap install', self.commands())
        self.assertNotIn('apt ', self.commands())

    def test_install_failures_propagate_with_clear_error(self):
        for field, detail in [('SNAP_EXIT', 'installation failed'),
                              ('SEED_EXIT', 'readiness timed out'),
                              ('SYSTEMD_EXIT', 'Cannot start')]:
            with self.subTest(field=field):
                self.enable_snap()
                self.env[field] = '42'
                result = self.run_ops('--install-chromium')
                self.assertEqual(66, result.returncode)
                self.assertIn(detail, result.stderr)
                del self.env[field]
        self.assertFalse(self.state.exists())

    def test_missing_offline_cache_does_not_block_online_chromium(self):
        (self.cache / 'snapd.deb').unlink()
        self.assertEqual(0, self.run_ops('--install-chromium').returncode)
        self.assertIn('snap install chromium --channel=stable', self.commands())
        self.assertNotIn('offline.list', self.commands())
        self.assertEqual(64, self.run_ops('--install-chromium', 'arbitrary').returncode)

    def test_progress_tracks_online_apt_seed_install_and_verification(self):
        result = self.run_ops('--install-chromium')
        self.assertEqual(0, result.returncode, result.stderr)
        for task in ('chromium-check', 'chromium-apt-update', 'chromium-packages',
                     'snap-ready', 'chromium-install', 'chromium-verify'):
            self.assertIn(f'MAXIEMS_PROGRESS_V1|{task}|Running', result.stderr)
            self.assertIn(f'MAXIEMS_PROGRESS_V1|{task}|Passed', result.stderr)
        self.assertNotIn('MAXIEMS_PROGRESS_V1|offline-cache|', result.stderr)

    def test_progress_reports_seed_failure_without_install_passed(self):
        self.env['SEED_EXIT'] = '42'
        result = self.run_ops('--install-chromium')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('MAXIEMS_PROGRESS_V1|snap-ready|Failed', result.stderr)
        self.assertNotIn('MAXIEMS_PROGRESS_V1|chromium-install|Passed', result.stderr)


if __name__ == '__main__':
    unittest.main()
