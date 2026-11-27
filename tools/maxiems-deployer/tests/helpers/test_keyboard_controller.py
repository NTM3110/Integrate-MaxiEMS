"""Exercise keyboard visibility, process reuse, and bounded Sway cleanup."""

import os
import json
import signal
from pathlib import Path
import re
import subprocess
import tempfile
import time
import unittest


REPO = Path(__file__).resolve().parents[4]
CONTROLLER = REPO / 'scripts/maxiems-keyboard-controller'
HELPER = REPO / 'tools/maxiems-deployer/remote/usr/local/sbin/maxiems-keyboard'


class KeyboardControllerTests(unittest.TestCase):
    def test_helper_explains_unread_fifo_timeout(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fifo = root / 'kbd-command'
            os.mkfifo(fifo)
            helper = root / 'maxiems-keyboard'
            helper.write_text(HELPER.read_text().replace(
                "readonly fifo='/var/lib/maxiems/kbd/kbd-command'",
                f"readonly fifo='{fifo}'",
            ))
            helper.chmod(0o755)
            result = subprocess.run(
                [str(helper), 'normal'], capture_output=True, text=True,
                timeout=4,
            )
            self.assertEqual(result.returncode, 124)
            self.assertIn('did not accept the command', result.stderr)

    def test_force_helper_has_legacy_normal_fallback(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fifo = root / 'kbd-command'
            os.mkfifo(fifo)
            reader = os.open(fifo, os.O_RDWR | os.O_NONBLOCK)
            helper = root / 'helper'
            helper.write_text(HELPER.read_text().replace(
                "readonly fifo='/var/lib/maxiems/kbd/kbd-command'", f"readonly fifo='{fifo}'"))
            helper.chmod(0o755)
            try:
                result = subprocess.run([str(helper), 'force-normal'], capture_output=True, text=True, timeout=3)
                self.assertEqual(0, result.returncode)
                commands = os.read(reader, 4096).decode().splitlines()
                self.assertEqual(['force-normal', 'normal'], commands)
                self.assertEqual(['normal'], [c for c in commands if c in {'normal', 'dialer', 'hide'}])
                invalid = subprocess.run([str(helper), 'force-normal;reboot'], capture_output=True, timeout=3)
                self.assertNotEqual(0, invalid.returncode)
            finally:
                os.close(reader)

    def test_force_restarts_keyboard_and_survives_obsolete_hide(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fifo, keyboard = root / 'kbd-command', root / 'fake-wvkbd'
            keyboard.write_text('#!/usr/bin/env bash\nexec -a "$0" /usr/bin/python3 -c '
                                "'import signal; signal.signal(signal.SIGUSR2, signal.SIG_IGN); signal.pause()'\n")
            keyboard.chmod(0o755)
            controller = root / 'controller'
            controller.write_text(CONTROLLER.read_text().replace(
                'fifo=/var/lib/maxiems/kbd/kbd-command', f'fifo={fifo}').replace(
                'keyboard=/opt/maxiems/current/helpers/wvkbd-mobintl', f'keyboard={keyboard}').replace('chgrp openems "$fifo"', ':'))
            controller.chmod(0o755)
            process = subprocess.Popen([str(controller)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                deadline = time.monotonic() + 2
                while not fifo.is_fifo() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self._send(fifo, 'normal')
                original = self._wait_for_keyboard(keyboard)
                self._send(fifo, 'hide\nforce-normal\nnormal')
                replacement = self._wait_for_keyboard(keyboard, excluding=original)
                self.assertNotEqual(original, replacement)
                self._send(fifo, 'hide')
                time.sleep(0.25)
                self.assertEqual([replacement], self._keyboard_pids(keyboard))
                time.sleep(2.05)
                self._send(fifo, 'hide')
                deadline = time.monotonic() + 2
                while self._keyboard_pids(keyboard) and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertEqual([], self._keyboard_pids(keyboard))
            finally:
                process.terminate()
                try: process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill(); process.wait(timeout=3)

    def test_unresponsive_keyboard_does_not_block_fifo(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fifo = root / 'kbd-command'
            keyboard = root / 'fake-wvkbd'
            keyboard.write_text(
                '#!/usr/bin/env bash\n'
                'exec -a "$0" /usr/bin/python3 -c '
                "'import signal; signal.signal(signal.SIGTERM, signal.SIG_IGN); "
                "signal.signal(signal.SIGUSR2, signal.SIG_IGN); "
                "signal.pause()'\n"
            )
            keyboard.chmod(0o755)
            controller = root / 'controller'
            controller.write_text(
                CONTROLLER.read_text().replace(
                    'fifo=/var/lib/maxiems/kbd/kbd-command', f'fifo={fifo}'
                ).replace(
                    'keyboard=/opt/maxiems/current/helpers/wvkbd-mobintl',
                    f'keyboard={keyboard}'
                ).replace('chgrp openems "$fifo"', ':')
            )
            controller.chmod(0o755)
            stale = subprocess.Popen(
                [str(keyboard)], stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            stale_pid = self._wait_for_keyboard(keyboard)
            process = subprocess.Popen(
                [str(controller)], stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            try:
                deadline = time.monotonic() + 2
                while not fifo.is_fifo() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue(fifo.is_fifo())
                self._send(fifo, 'normal')
                first_pid = self._wait_for_keyboard(keyboard, excluding=stale_pid)
                self.assertIsNotNone(stale.poll())
                # Repeated touches/commands for the same layout keep it open.
                self._send(fifo, 'normal')
                self.assertEqual([first_pid], self._keyboard_pids(keyboard))
                # Blur/show bursts keep the process and buffered commands survive.
                self._send(fifo, 'hide\nnormal\nnormal')
                time.sleep(0.35)
                self.assertEqual([first_pid], self._keyboard_pids(keyboard))
                inode = fifo.stat().st_ino
                duplicate = subprocess.run([str(controller)], timeout=2)
                self.assertEqual(duplicate.returncode, 0)
                self.assertEqual(inode, fifo.stat().st_ino)
                self.assertEqual([first_pid], self._keyboard_pids(keyboard))
                self._send(fifo, 'dialer')
                second_pid = self._wait_for_keyboard(keyboard, excluding=first_pid)
                self.assertNotEqual(first_pid, second_pid)
                self._send(fifo, 'hide')
                deadline = time.monotonic() + 2
                while self._keyboard_pids(keyboard) and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertEqual([], self._keyboard_pids(keyboard))
                self._send(fifo, 'normal')
                self._wait_for_keyboard(keyboard)
                self.assertIsNone(process.poll())
            finally:
                process.terminate()
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=3)
                if stale.poll() is None:
                    stale.kill()
                stale.wait(timeout=3)

    def test_same_layout_survives_startup_and_reopens_its_hidden_surface(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fifo, state = root / 'kbd-command', root / 'visibility'
            keyboard = root / 'fake-wvkbd'
            # Like wvkbd's Hide button, SIGUSR1 hides the surface without exiting.
            keyboard.write_text(
                '#!/usr/bin/env bash\nexec -a "$0" /usr/bin/python3 -c \'\n'
                'import signal, time\nfrom pathlib import Path\n'
                f'state = Path({json.dumps(str(state))})\n'
                'state.write_text("starting")\ntime.sleep(0.4)\n'
                'signal.signal(signal.SIGUSR1, lambda *_: state.write_text("hidden"))\n'
                'signal.signal(signal.SIGUSR2, lambda *_: state.write_text("visible"))\n'
                'state.write_text("visible")\n'
                'while True: signal.pause()\n\'\n'
            )
            keyboard.chmod(0o755)
            controller = root / 'controller'
            controller.write_text(CONTROLLER.read_text().replace(
                'fifo=/var/lib/maxiems/kbd/kbd-command', f'fifo={fifo}'
            ).replace(
                'keyboard=/opt/maxiems/current/helpers/wvkbd-mobintl', f'keyboard={keyboard}'
            ).replace('chgrp openems "$fifo"', ':'))
            controller.chmod(0o755)
            process = subprocess.Popen([str(controller)], stdout=subprocess.DEVNULL,
                                       stderr=subprocess.DEVNULL)
            try:
                deadline = time.monotonic() + 2
                while not fifo.is_fifo() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue(fifo.is_fifo())
                for mode in ['normal', 'dialer']:
                    self._send(fifo, mode)
                    self._wait_for_visibility(state, 'starting')
                    pid = self._wait_for_keyboard(keyboard)
                    # Fast taps arrive before the signal handler is installed.
                    self._send(fifo, mode)
                    self._send(fifo, mode)
                    self._wait_for_visibility(state, 'visible')
                    self.assertEqual([pid], self._keyboard_pids(keyboard))
                    for _ in range(2):
                        os.kill(pid, signal.SIGUSR1)
                        self._wait_for_visibility(state, 'hidden')
                        self._send(fifo, mode)
                        self._wait_for_visibility(state, 'visible')
                        self.assertEqual([pid], self._keyboard_pids(keyboard))
                    os.kill(pid, signal.SIGTERM)
                    deadline = time.monotonic() + 2
                    while self._keyboard_pids(keyboard) and time.monotonic() < deadline:
                        time.sleep(0.01)
                    self.assertEqual([], self._keyboard_pids(keyboard))
                    state.unlink()
                    self._send(fifo, mode)
                    self._wait_for_visibility(state, 'visible')
                    replacement_pid = self._wait_for_keyboard(keyboard, excluding=pid)
                    self.assertEqual([replacement_pid], self._keyboard_pids(keyboard))
                    self._send(fifo, 'hide')
                    deadline = time.monotonic() + 2
                    while self._keyboard_pids(keyboard) and time.monotonic() < deadline:
                        time.sleep(0.01)
                    self.assertEqual([], self._keyboard_pids(keyboard))
                    state.unlink()
            finally:
                process.terminate()
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=3)

    def _wait_for_visibility(self, state: Path, expected: str):
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            if state.exists() and state.read_text() == expected:
                return
            time.sleep(0.01)
        self.fail(f'Keyboard did not become {expected}')

    @staticmethod
    def _keyboard_pids(keyboard: Path):
        result = subprocess.run(
            ['/usr/bin/pgrep', '-u', str(os.getuid()), '-f',
             f'^{re.escape(str(keyboard))}([[:space:]]|$)'],
            capture_output=True, text=True,
        )
        return [int(pid) for pid in result.stdout.split()]

    def _wait_for_keyboard(self, keyboard: Path, excluding: int | None = None):
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            pids = [pid for pid in self._keyboard_pids(keyboard) if pid != excluding]
            if pids:
                return pids[0]
            time.sleep(0.01)
        self.fail('Keyboard process did not start')

    @staticmethod
    def _send(fifo: Path, action: str):
        result = subprocess.run(
            ['/usr/bin/timeout', '2s', '/usr/bin/bash', '-c',
             'printf "%s\\n" "$1" > "$2"', '_', action, str(fifo)],
            capture_output=True, text=True, timeout=3,
        )
        if result.returncode != 0:
            raise AssertionError(
                f'{action} was not accepted: {result.returncode} {result.stderr}'
            )


if __name__ == '__main__':
    unittest.main()
