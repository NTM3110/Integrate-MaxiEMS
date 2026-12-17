import subprocess
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
OPERATIONS = ROOT / 'remote/usr/local/libexec/maxiems-kiosk-ops'
CURRENT_INCLUDE = ROOT / 'remote/etc/sway/maxiems-kiosk.conf'


class KioskUpgradeTest(unittest.TestCase):
    def test_prior_system_service_include_is_managed(self):
        previous = (
            '# MAXiEMS BMS kiosk: the system service discovers this Sway session safely.\n'
            'output * dpms on\n'
            "exec /usr/bin/env sh -c '[ ! -x /opt/maxiems/current/helpers/"
            'maxiems-keyboard-controller ] || exec /opt/maxiems/current/helpers/'
            "maxiems-keyboard-controller'\n"
        )
        self.assertTrue(self.recognized(previous))
        self.assertTrue(self.recognized(CURRENT_INCLUDE.read_text()))
        self.assertTrue(self.recognized(CURRENT_INCLUDE.read_text().replace(
            '    calibration_matrix', '   calibration_matrix')))
        self.assertFalse(self.recognized(previous + 'exec chromium --kiosk https://example.com\n'))
        self.assertFalse(self.recognized(previous.replace('system service discovers',
                                                          'another service discovers')))

    def test_standalone_wallpaper_include_is_managed_but_operator_path_is_not(self):
        current = CURRENT_INCLUDE.read_text()
        self.assertTrue(self.recognized(current.replace(
            '/opt/maxiems/current/remote/', '/opt/maxiems/kiosk-autostart/current/remote/')))
        self.assertFalse(self.recognized(current.replace(
            '/opt/maxiems/current/remote/', '/home/admin/custom/')))

    def test_touch_matrix_is_loaded_once_after_fresh_upgrade_and_reapply(self):
        script = OPERATIONS.read_text()
        start = script.index('if [[ ! -f "$sway_config" ]]; then')
        end = script.index('\n/usr/bin/systemctl daemon-reload', start)
        # Exercise actual main-config write block with isolated files; ownership is
        # outside this fixture, and all service/package calls are excluded.
        write_config = script[start:end].replace('/usr/bin/chown admin:"$user_group" "$sway_config"', ':')
        include_line = 'include ~/.config/sway/config.d/maxiems-kiosk.conf'
        matrix = '    calibration_matrix 0 -1 1 1 0 0'
        self.assertEqual(1, CURRENT_INCLUDE.read_text().count(matrix))
        for previous, append in (
            ('', True),
            ('# Personal setting\noutput * scale 1\n', True),
            ('include /etc/sway/config.d/*\n', True),
            (include_line + '\n', False),
            ('include config.d/*\n', False),
            ('include ~/.config/sway/config.d/*.conf # User settings\n', False),
            ('include /home/admin/.config/sway/config.d/*\n', False),
        ):
            with self.subTest(previous=previous), tempfile.TemporaryDirectory() as directory:
                config = Path(directory) / 'config'
                if previous:
                    config.write_text(previous)
                for _ in range(2):
                    subprocess.run(['bash', '-ec',
                        'sway_config="$1"; include_line="$2"\n' + write_config,
                        'bash', str(config), include_line], check=True)
                content = config.read_text()
                self.assertEqual(previous.count(include_line) + int(append), content.count(include_line))
                self.assertTrue(content.startswith(previous))
                if not append:
                    self.assertEqual(previous, content)
                self.assertNotIn('calibration_matrix', content)

    @staticmethod
    def recognized(content):
        script = OPERATIONS.read_text()
        start = script.index('is_known_system_service_sway_include() {')
        end = script.index('\n}\n', start) + 2
        function = script[start:end]
        with tempfile.TemporaryDirectory() as directory:
            include = Path(directory) / 'maxiems-kiosk.conf'
            include.write_text(content)
            result = subprocess.run(
                ['bash', '-c', function + '\nsway_include="$1"\n'
                 'is_known_system_service_sway_include', 'bash', str(include)],
                check=False, capture_output=True, text=True,
            )
            return result.returncode == 0


if __name__ == '__main__':
    unittest.main()
