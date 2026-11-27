"""Kiểm builder thật với build tools giả, không build Java hoặc deploy thiết bị."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]


class ManagementPasswordReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.tools = self.root / 'tools'
        self.tools.mkdir()
        shutil.copy2(ROOT / 'build-bms-release.sh', self.tools)
        for name in ('BMS_DEPLOY.md', 'release/install.sh', 'release/uninstall.sh',
                     'remote/usr/local/libexec/maxiems-bootstrap-helper'):
            target = self.tools / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text('fixture\n')
        self.executable('publish-linux.sh', '#!/bin/bash\nmkdir "$1"\nprintf fixture > "$1/maxiems-deployer"\n')
        self.executable('verify-linux-release.sh', '#!/bin/bash\nexit 0\n')
        # Only heavyweight publication tools are mocked. Execute the actual builder
        # credential creation and SHA256SUMS inventory unchanged.
        self.executable('build-bms-payload.py', '''import pathlib,sys,zipfile
output = pathlib.Path(sys.argv[sys.argv.index('--output') + 1])
with zipfile.ZipFile(output, 'w') as archive:
    archive.writestr('release.txt', 'v0.0.43 - 2026-11-18\\n')
output.with_name('payload.zip.manifest.json').write_text('{}')
''')
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        jq = self.bin / 'jq'
        jq.write_text('#!/bin/bash\nif [[ "$1" == -er ]]; then printf "%064d\\n" 0; else printf "releaseId=fixture\\n"; fi\n')
        jq.chmod(0o755)
        self.ui = self.root / 'ui'
        self.ui.mkdir()
        self.packages = self.root / 'packages'
        self.packages.mkdir()
        self.output = self.root / 'release'

    def executable(self, name, content):
        path = self.tools / name
        path.write_text(content)
        path.chmod(0o755)

    def build(self, password_file=None):
        environment = os.environ.copy()
        environment.pop('MAXIEMS_MANAGEMENT_PASSWORD_FILE', None)
        if password_file is not None:
            environment['MAXIEMS_MANAGEMENT_PASSWORD_FILE'] = str(password_file)
        environment['PATH'] = str(self.bin) + os.pathsep + environment['PATH']
        return subprocess.run(
            ['bash', str(self.tools / 'build-bms-release.sh'), str(self.ui),
             str(self.packages), 'amd64', str(self.output)], env=environment,
            text=True, capture_output=True, check=False)

    def assert_private_editable_input(self, expected, result):
        self.assertEqual(0, result.returncode, result.stderr)
        password = self.output / 'openems-management-password.txt'
        self.assertEqual(expected, password.read_bytes())
        self.assertEqual(0o600, password.stat().st_mode & 0o777)
        self.assertNotIn(password.name, (self.output / 'SHA256SUMS').read_text())
        with zipfile.ZipFile(self.output / 'payload.zip') as archive:
            self.assertNotIn(password.name, archive.namelist())
        self.assertNotIn(expected.decode().strip(), result.stdout + result.stderr)
        # Editing the deployment password must not invalidate executable checksums.
        password.write_text('edited-operator-password\n')
        verified = subprocess.run(['sha256sum', '--check', '--strict', 'SHA256SUMS'],
                                  cwd=self.output, text=True, capture_output=True, check=False)
        self.assertEqual(0, verified.returncode, verified.stderr)

    def test_no_operator_password_file_keeps_release_free_of_credentials(self):
        result = self.build()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse((self.output / 'openems-management-password.txt').exists())

    def test_explicit_operator_file_is_private_without_logging_secret(self):
        source = self.root / 'operator-secret'
        source.write_bytes(b'operator-private-override\n')
        source.chmod(0o600)
        self.assert_private_editable_input(source.read_bytes(), self.build(source))

    def test_missing_explicit_operator_file_is_rejected(self):
        result = self.build(self.root / 'missing-secret')
        self.assertNotEqual(0, result.returncode)
        self.assertFalse((self.output / 'openems-management-password.txt').exists())


if __name__ == '__main__':
    unittest.main()
