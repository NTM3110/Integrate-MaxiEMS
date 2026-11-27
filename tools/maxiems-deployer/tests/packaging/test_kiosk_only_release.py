import hashlib
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]
ENTRIES = (
    "remote/etc/systemd/system/maxiems-kiosk.service",
    "remote/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf",
    "remote/etc/profile.d/90-maxiems-kiosk-sway.sh",
    "remote/etc/sway/maxiems-kiosk.conf",
    "remote/usr/local/libexec/maxiems-kiosk-supervisor",
    "remote/usr/local/libexec/maxiems-kiosk-ops",
    "remote/usr/local/libexec/maxiems-helper-common",
    "remote/usr/share/maxiems/logoAT_1280x800.png",
)


class KioskOnlyReleaseTest(unittest.TestCase):
    def test_package_contains_only_current_kiosk_assets_and_verifies(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            source = base / "full"
            source.mkdir()
            payload = source / "payload.zip"
            with zipfile.ZipFile(payload, "w") as archive:
                for entry in ENTRIES:
                    archive.write(ROOT / entry, entry)
                archive.writestr("ui/index.html", "untouched UI")
                archive.writestr("edge/openems.jar", "untouched Edge")
            (source / "release.txt").write_text("releaseId=20261022050507-bfd7355550ec\n")
            checksums = "".join(
                f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.name}\n"
                for path in (payload, source / "release.txt")
            )
            (source / "SHA256SUMS").write_text(checksums)

            output = base / "kiosk"
            subprocess.run([ROOT / "build-kiosk-only-release.sh", source, output], check=True,
                           capture_output=True, text=True)
            subprocess.run([output / "install.sh", "--verify-package"], check=True,
                           capture_output=True, text=True)
            for entry in ENTRIES:
                expected = (ROOT / entry).read_bytes()
                if entry.endswith("maxiems-kiosk.conf"):
                    expected = expected.replace(b"/opt/maxiems/current/remote/usr/share/maxiems/",
                        b"/opt/maxiems/kiosk-autostart/current/remote/usr/share/maxiems/")
                self.assertEqual(expected, (output / "assets" / entry).read_bytes())
            self.assertTrue((output / "supervisor-selector.sh").is_file())
            self.assertTrue((output / "assets/legacy/maxiems-sway-kiosk.conf").is_file())
            self.assertTrue((output / "assets/legacy/maxiems-kiosk-supervisor-selector").is_file())
            self.assertTrue((output / "assets/legacy/90-maxiems-kiosk-sway.sh").is_file())
            self.assertTrue((output / "assets/legacy/90-maxiems-kiosk-autologin.conf").is_file())
            for name, config in [
                ("maxiems-full-sway-before-gesture.conf", ROOT / "remote/etc/sway/maxiems-kiosk.conf"),
                ("maxiems-kiosk-sway-before-gesture.conf",
                 output / "assets/remote/etc/sway/maxiems-kiosk.conf"),
            ]:
                expected = ''.join(line for line in config.read_text().splitlines(keepends=True)
                                   if 'maxiems-keyboard-gesture' not in line)
                self.assertEqual(expected, (output / "assets/legacy" / name).read_text())
            self.assertIn(
                "Type=idle",
                (output / "assets/remote/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf").read_text(),
            )
            self.assertEqual(
                (ROOT.parent.parent.parent / "maxicom-bms-svelte/static/MAXiCom_Logo.png").read_bytes(),
                (output / "assets/remote/usr/local/libexec/maxiems-logo.png").read_bytes(),
            )
            self.assertIn("/opt/maxiems/kiosk-autostart/current",
                          (output / "supervisor-selector.sh").read_text())
            self.assertNotIn("An existing MaxiEMS full release is required",
                             (output / "install.sh").read_text())
            self.assertFalse((output / "assets/ui").exists())
            self.assertFalse((output / "assets/edge").exists())
            self.assertRegex((output / "release.txt").read_text(),
                             r"releaseId=\d{14}-[0-9a-f]{12}")
            self.assertIn("sourceFullReleaseId=20261022050507-bfd7355550ec",
                          (output / "release.txt").read_text())
            # Bundle mới chuyển metadata sang build-info.txt; bundle cũ vẫn được đọc.
            (source / "build-info.txt").write_text((source / "release.txt").read_text())
            (source / "release.txt").write_text("MaxiEMS Release History\nv0.0.22 - 2026-10-26\n")
            (source / "SHA256SUMS").write_text("".join(
                f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.name}\n"
                for path in (payload, source / "release.txt", source / "build-info.txt")))
            new_output = base / "kiosk-new-source"
            subprocess.run([ROOT / "build-kiosk-only-release.sh", source, new_output],
                           check=True, capture_output=True, text=True)
            self.assertIn("sourceFullReleaseId=20261022050507-bfd7355550ec",
                          (new_output / "release.txt").read_text())
            (output / "assets" / ENTRIES[0]).write_text("tampered")
            failure = subprocess.run([output / "install.sh", "--verify-package"],
                                     capture_output=True, text=True)
            self.assertNotEqual(0, failure.returncode)


    def test_legacy_full_payload_without_wallpaper_remains_supported(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            source = base / 'full'
            source.mkdir()
            payload = source / 'payload.zip'
            with zipfile.ZipFile(payload, 'w') as archive:
                for entry in ENTRIES:
                    if entry.endswith('logoAT_1280x800.png'):
                        continue
                    data = (ROOT / entry).read_bytes()
                    if entry.endswith('maxiems-kiosk.conf'):
                        data = b'\n'.join(line for line in data.split(b'\n') if not line.startswith(b'output * bg '))
                    archive.writestr(entry, data)
            (source / 'release.txt').write_text('releaseId=20261022050507-bfd7355550ec\n')
            (source / 'SHA256SUMS').write_text(''.join(
                f'{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.name}\n'
                for p in (payload, source / 'release.txt')))
            output = base / 'kiosk'
            result = subprocess.run([ROOT / 'build-kiosk-only-release.sh', source, output],
                capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertFalse((output / 'assets/remote/usr/share/maxiems/logoAT_1280x800.png').exists())
            self.assertNotIn('logoAT_1280x800.png', (output / 'assets/remote/etc/sway/maxiems-kiosk.conf').read_text())



if __name__ == "__main__":
    unittest.main()
