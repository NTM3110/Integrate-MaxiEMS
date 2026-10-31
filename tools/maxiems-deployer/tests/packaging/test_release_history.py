"""Kiểm tra lịch sử công khai và metadata kỹ thuật trong bundle cũ/mới."""
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
EXPRESSION = '"releaseId=\\(.releaseId)\\nbuildTimestampUtc=\\(.buildTimestampUtc)\\ngitRevision=\\(.gitRevision)\\npayloadHash=\\(.payloadHash)"'


class ReleaseHistoryTest(unittest.TestCase):
    def fixture(self, base, modern):
        manifest = dict(releaseId='20261026025300-48f2a73d54e5',
                        buildTimestampUtc='2026-10-26T02:53:00Z',
                        gitRevision='a' * 40, payloadHash='4' * 64,
                        files=[dict(path='release.txt')])
        if modern:
            manifest['releaseVersion'] = 'v0.0.22'
        history = 'MaxiEMS Release History\n=======================\n\nv0.0.22 - 2026-10-26\n-------------------\n- Fixture.\n'
        metadata = subprocess.check_output(['jq', '-r', EXPRESSION],
                                           input=json.dumps(manifest), text=True)
        with zipfile.ZipFile(base / 'payload.zip', 'w') as archive:
            archive.writestr('manifest.json', json.dumps(manifest))
            if modern:
                archive.writestr('release.txt', history)
        (base / 'payload.zip.manifest.json').write_text(json.dumps(manifest))
        (base / 'release.txt').write_text(history if modern else metadata)
        if modern:
            (base / 'build-info.txt').write_text(metadata)
        (base / 'maxiems-deployer').write_text('#!/bin/sh\nexit 0\n')
        (base / 'maxiems-deployer').chmod(0o755)
        self.checksum(base)
        return manifest, history, metadata

    def checksum(self, base):
        (base / 'SHA256SUMS').write_text(''.join(
            f'{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.name}\n'
            for path in sorted(base.iterdir()) if path.name != 'SHA256SUMS'))

    def verify(self, base):
        return subprocess.run([ROOT / 'verify-linux-release.sh', base, '--cli-only'],
                              capture_output=True, text=True)

    def test_new_and_legacy_and_retrofit_bundle(self):
        for modern in (False, True):
            with self.subTest(modern=modern), tempfile.TemporaryDirectory() as temporary:
                base = Path(temporary)
                _, history, metadata = self.fixture(base, modern)
                result = self.verify(base)
                self.assertEqual(0, result.returncode, result.stderr)
                if not modern:
                    (base / 'build-info.txt').write_text(metadata)
                    (base / 'release.txt').write_text(history)
                    self.checksum(base)
                    self.assertEqual(0, self.verify(base).returncode)
                (base / 'build-info.txt').write_text(metadata + 'tampered\n')
                self.checksum(base)
                self.assertNotEqual(0, self.verify(base).returncode)

    def test_new_bundle_rejects_history_not_in_payload_even_with_new_checksums(self):
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            self.fixture(base, True)
            with (base / 'release.txt').open('a') as stream:
                stream.write('- Not in payload.\n')
            self.checksum(base)
            self.assertNotEqual(0, self.verify(base).returncode)

    def test_target_derives_build_info_without_overwriting_history(self):
        helper = (ROOT / 'remote/usr/local/libexec/maxiems-deploy-ops').read_text()
        metadata_end = "\t/usr/bin/printf 'build-info.txt\\n' >> \"$expected_files\""
        snippet_start = helper.index('\t# Lịch sử release mới')
        snippet_end = helper.index(metadata_end, snippet_start) + len(metadata_end)
        snippet = helper[snippet_start:snippet_end]
        # local chỉ dùng bên trong function của helper.
        snippet = snippet.replace('\t\tlocal public_version', '\t\tpublic_version=')
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            manifest, history, metadata = self.fixture(base, True)
            (base / 'manifest.json').write_text(json.dumps(manifest))
            command = 'set -euo pipefail\ndie() { echo "$1" >&2; exit 1; }\nstaging=$1\nexpected_files=$1/expected\n' + snippet
            result = subprocess.run(['bash', '-c', command, 'fixture', str(base)],
                                    capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(history, (base / 'release.txt').read_text())
            self.assertEqual(metadata, (base / 'build-info.txt').read_text())
            manifest['releaseVersion'] = 'v0.0.99'
            (base / 'manifest.json').write_text(json.dumps(manifest))
            self.assertNotEqual(0, subprocess.run(['bash', '-c', command, 'fixture', str(base)],
                                                 capture_output=True).returncode)


if __name__ == '__main__':
    unittest.main()
