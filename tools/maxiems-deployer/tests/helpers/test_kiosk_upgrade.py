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
