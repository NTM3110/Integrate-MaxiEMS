"""Exercise the Sway keyboard controller when wvkbd ignores SIGTERM."""

import os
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

    def test_unresponsive_keyboard_does_not_block_fifo(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fifo = root / 'kbd-command'
            keyboard = root / 'fake-wvkbd'
            keyboard.write_text(
                '#!/usr/bin/env bash\n'
                'exec -a "$0" /usr/bin/python3 -c '
                "'import signal; signal.signal(signal.SIGTERM, signal.SIG_IGN); "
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
