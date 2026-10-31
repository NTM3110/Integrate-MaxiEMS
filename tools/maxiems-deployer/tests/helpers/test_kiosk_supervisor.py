"""Kiosk readiness and child lifecycle without a graphical session."""

import importlib.machinery
import importlib.util
import os
from pathlib import Path
import socket
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from unittest.mock import Mock, patch, mock_open


SOURCE = Path(__file__).resolve().parents[2] / 'remote/usr/local/libexec/maxiems-kiosk-supervisor'


def load():
    loader = importlib.machinery.SourceFileLoader('maxiems_kiosk_supervisor_test', str(SOURCE))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


class KioskSupervisorTests(unittest.TestCase):
    def setUp(self):
        self.kiosk = load()

    def test_browser_selection_prefers_verified_snap(self):
        with patch.object(self.kiosk.os, 'access', return_value=True), \
                patch.object(self.kiosk.subprocess, 'run', side_effect=[
                    Mock(returncode=0), Mock(returncode=0, stdout='Chromium 123.0')]):
            self.assertEqual('/snap/bin/chromium', self.kiosk.chromium_command())

    def test_orphan_snap_falls_back_to_usable_native(self):
        with patch.object(self.kiosk.os, 'access', return_value=True), \
                patch('builtins.open', mock_open(read_data=b'ELF native binary')), \
                patch.object(self.kiosk.subprocess, 'run', side_effect=[
                    Mock(returncode=1), Mock(returncode=0, stdout='Chromium 123.0')]):
            self.assertEqual('/usr/bin/chromium', self.kiosk.chromium_command())

    def test_snap_transition_wrapper_without_snap_launcher_is_rejected(self):
        with patch.object(self.kiosk.os, 'access', side_effect=lambda path, _: path == '/usr/bin/chromium-browser'), \
                patch('builtins.open', mock_open(read_data=b'#!/bin/sh\nexec /snap/bin/chromium "$@"')), \
                patch.object(self.kiosk.subprocess, 'run') as run:
            self.assertIsNone(self.kiosk.chromium_command())
            run.assert_not_called()

    def test_native_chromium_browser_command_remains_supported(self):
        with patch.object(self.kiosk.os, 'access', side_effect=lambda path, _: path == '/usr/bin/chromium-browser'), \
                patch('builtins.open', mock_open(read_data=b'ELF native binary')), \
                patch.object(self.kiosk.subprocess, 'run', return_value=Mock(returncode=0, stdout='Chromium 123.0')):
            self.assertEqual('/usr/bin/chromium-browser', self.kiosk.chromium_command())

    def test_only_bms_static_page_is_ready(self):
        response = Mock()
        response.status = 200
        response.read.return_value = b'<!doctype html><html data-sveltekit-preload-data="hover">'
        response.__enter__ = Mock(return_value=response)
        response.__exit__ = Mock(return_value=None)
        with patch.object(self.kiosk.urllib.request, 'urlopen', return_value=response):
            self.assertTrue(self.kiosk.ready())
            response.read.return_value = b'<html>Generic 200 page</html>'
            self.assertFalse(self.kiosk.ready())
            response.status = 404
            response.read.return_value = b'<!doctype html><html data-sveltekit-preload-data="hover">'
            self.assertFalse(self.kiosk.ready())

    def test_waiting_page_has_reload_button_and_reports_site_readiness(self):
        server = self.kiosk.ThreadingHTTPServer(('127.0.0.1', 0), self.kiosk.WaitingPage)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        url = f'http://127.0.0.1:{server.server_port}'
        try:
            page = urllib.request.urlopen(url + '/', timeout=2).read().decode()
            self.assertIn('>Reload</button>', page)
            self.assertIn('<img src="/logo.png" alt="MAXiCom logo">', page)
            self.assertIn('The service is down or has not started yet', page)
            self.assertNotIn('MAXiEMS BMS is starting', page)
            self.assertNotIn('BMS service', page)
            self.assertIn("location.replace('http://localhost:80')", page)
            logo = SOURCE.parents[7] / 'maxicom-bms-svelte/static/MAXiCom_Logo.png'
            with patch.object(self.kiosk, 'LOGO_PATH', logo):
                with urllib.request.urlopen(url + '/logo.png', timeout=2) as response:
                    self.assertEqual('image/png', response.headers['Content-Type'])
                    self.assertEqual(logo.read_bytes(), response.read())
            with patch.object(self.kiosk, 'ready', side_effect=(False, True)):
                with self.assertRaises(urllib.error.HTTPError) as unavailable:
                    urllib.request.urlopen(url + '/status', timeout=2)
                self.assertEqual(503, unavailable.exception.code)
                with urllib.request.urlopen(url + '/status', timeout=2) as available:
                    self.assertEqual(200, available.status)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_stops_and_reaps_browser_before_relaunch(self):
        child = Mock()
        child.poll.return_value = None
        self.kiosk.child = child
        self.kiosk.stop_child()
        child.terminate.assert_called_once()
        child.wait.assert_called_once_with(timeout=5)
        self.assertIsNone(self.kiosk.child)

    def test_managed_profile_removes_stale_singleton_locks_only(self):
        with tempfile.TemporaryDirectory() as root:
            profile = Path(root) / 'profile'
            profile.mkdir()
            (profile / 'SingletonLock').symlink_to('old-host-123')
            (profile / 'SingletonCookie').write_text('stale')
            (profile / 'Preferences').write_text('keep')

            self.kiosk.prepare_profile(profile)

            self.assertFalse((profile / 'SingletonLock').exists())
            self.assertFalse((profile / 'SingletonCookie').exists())
            self.assertEqual('keep', (profile / 'Preferences').read_text())
            self.assertEqual(0o700, profile.stat().st_mode & 0o777)

    def test_discovers_only_private_owned_wayland_socket(self):
        with tempfile.TemporaryDirectory() as root:
            runtime = Path(root) / str(os.getuid())
            runtime.mkdir(mode=0o700)
            display = runtime / 'wayland-1'
            with socket.socket(socket.AF_UNIX) as wayland:
                wayland.bind(str(display))
                self.assertEqual((str(runtime), 'wayland-1'),
                                 self.kiosk.discover_wayland(root))

                (runtime / 'wayland-2').symlink_to(display)
                self.assertEqual((str(runtime), 'wayland-1'),
                                 self.kiosk.discover_wayland(root))

                runtime.chmod(0o755)
                self.assertIsNone(self.kiosk.discover_wayland(root))

    def test_missing_runtime_or_non_socket_is_not_a_session(self):
        with tempfile.TemporaryDirectory() as root:
            self.assertIsNone(self.kiosk.discover_wayland(root))
            runtime = Path(root) / str(os.getuid())
            runtime.mkdir(mode=0o700)
            (runtime / 'wayland-1').write_text('not a socket')
            self.assertIsNone(self.kiosk.discover_wayland(root))

    def test_xwayland_requires_a_socket_owned_by_kiosk_user(self):
        with tempfile.TemporaryDirectory() as root:
            self.assertIsNone(self.kiosk.discover_x11(root))
            (Path(root) / 'X0').write_text('not a socket')
            self.assertIsNone(self.kiosk.discover_x11(root))
            with socket.socket(socket.AF_UNIX) as xwayland:
                xwayland.bind(str(Path(root) / 'X1'))
                self.assertEqual(':1', self.kiosk.discover_x11(root))
                (Path(root) / 'X2').symlink_to(Path(root) / 'X1')
                self.assertEqual(':1', self.kiosk.discover_x11(root))


if __name__ == '__main__':
    unittest.main()
