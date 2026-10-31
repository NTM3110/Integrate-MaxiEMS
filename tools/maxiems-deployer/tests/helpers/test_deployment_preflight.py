"""Kiểm tra probe chỉ đọc trước deploy bằng filesystem tạm, không dùng sudo."""
import json
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / 'src/Maxiems.Deployer.Infrastructure/Ssh/RemoteCommandEncoder.cs'


class DeploymentPreflightProbeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name) / 'maxiems'
        self.root.mkdir()
        source = SOURCE.read_text()
        command = source.split('internal const string InstalledDeploymentProbeCommand = """', 1)[1].split('""";', 1)[0]
        self.script = command.split("/bin/sh -c '", 1)[1].rsplit("'", 1)[0]
        self.script = self.script.replace('/var/lib/maxiems', str(self.root))
        self.script = self.script.replace('/etc/maxiems', str(self.root / 'legacy'))

    def run_probe(self):
        return subprocess.run(['/bin/sh', '-c', self.script], text=True, capture_output=True, check=False)

    def test_fresh_has_no_configuration_or_profile(self):
        result = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(dict(configurationExists=False, profile=None, managedBridgesExist=False, legacyConfigurationExists=False), json.loads(result.stdout))

    def test_existing_profile_and_managed_bridge_reported_without_changes(self):
        for profile in ('demo', 'real'):
            with self.subTest(profile=profile):
                marker = self.root / 'state/bms/deployment-profile'
                marker.parent.mkdir(parents=True, exist_ok=True)
                marker.write_text(profile + '\n')
                bridge = self.root / 'shared/config/Bridge/BmsModbus/Serial/maxiems-modbus0.config'
                bridge.parent.mkdir(parents=True, exist_ok=True)
                bridge.write_text('operator setting stays intact\n')
                before = {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()}
                result = self.run_probe()
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(dict(configurationExists=True, profile=profile, managedBridgesExist=True, legacyConfigurationExists=False), json.loads(result.stdout))
                self.assertEqual(before, {p: p.read_bytes() for p in self.root.rglob('*') if p.is_file()})

    def test_unknown_marker_is_rejected(self):
        marker = self.root / 'state/bms/deployment-profile'
        marker.parent.mkdir(parents=True)
        marker.write_text('unexpected-profile')
        self.assertEqual(64, self.run_probe().returncode)

    def test_marker_symlink_is_rejected(self):
        marker = self.root / 'state/bms/deployment-profile'
        marker.parent.mkdir(parents=True)
        fixture = self.root / 'real-profile'
        fixture.write_text('real\n')
        marker.symlink_to(fixture)
        self.assertEqual(64, self.run_probe().returncode)

    def test_legacy_configuration_is_reported_without_reading_credentials(self):
        legacy = self.root / 'legacy/config'
        legacy.mkdir(parents=True)
        (legacy / 'Core.User.config').write_text('adminPassword="never-output-this"')
        result = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(json.loads(result.stdout)['legacyConfigurationExists'])
        self.assertNotIn('never-output-this', result.stdout + result.stderr)

    def test_local_helper_probe_has_exact_parity_with_remote_fixed_script(self):
        helper = (ROOT / 'remote/usr/local/libexec/maxiems-bootstrap-helper').read_text()
        local = helper.split('inspect_installed() {', 1)[1].split('\n}\n', 1)[0]
        local = local.replace('/var/lib/maxiems', str(self.root)).replace('/etc/maxiems', str(self.root / 'legacy'))
        normalize = lambda script: '\n'.join(line.strip() for line in script.splitlines() if line.strip())
        self.assertEqual(normalize(self.script), normalize(local))
        remote_result = self.run_probe()
        local_result = subprocess.run(['bash', '-c', 'set -euo pipefail\n' + local], capture_output=True, text=True)
        self.assertEqual((remote_result.returncode, remote_result.stdout), (local_result.returncode, local_result.stdout))
