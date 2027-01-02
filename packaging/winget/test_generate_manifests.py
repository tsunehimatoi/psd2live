"""Unit tests for packaging/winget/generate_manifests.py."""

from __future__ import annotations

from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import generate_manifests as gm  # noqa: E402


class GenerateManifestsTest(unittest.TestCase):
    def test_parse_checksums_and_generate_multi_file_manifests(self) -> None:
        x64_sha = "a" * 64
        arm64_sha = "b" * 64
        checksums = gm.parse_checksums(
            f"{x64_sha}  PSD2Live-4.1.0-windows-x64-setup.exe\n"
            f"{arm64_sha}  PSD2Live-4.1.0-windows-arm64-setup.exe\n"
            f"{'c' * 64}  PSD2Live-4.1.0-windows-x64-setup-ffmpeg.exe\n"
        )
        self.assertEqual(checksums["PSD2Live-4.1.0-windows-x64-setup.exe"], x64_sha.upper())
        self.assertEqual(checksums["PSD2Live-4.1.0-windows-arm64-setup.exe"], arm64_sha.upper())

        with tempfile.TemporaryDirectory() as tmp:
            out = gm.generate_manifests(
                "4.1.0",
                Path(tmp),
                x64_sha256=checksums["PSD2Live-4.1.0-windows-x64-setup.exe"],
                arm64_sha256=checksums["PSD2Live-4.1.0-windows-arm64-setup.exe"],
            )
            self.assertEqual(out.relative_to(Path(tmp)).as_posix(), "t/tsunehimatoi/p2l/4.1.0")
            expected_files = {
                "tsunehimatoi.p2l.yaml",
                "tsunehimatoi.p2l.installer.yaml",
                "tsunehimatoi.p2l.locale.en-US.yaml",
                "tsunehimatoi.p2l.locale.zh-CN.yaml",
                "tsunehimatoi.p2l.locale.ja-JP.yaml",
                "tsunehimatoi.p2l.locale.ko-KR.yaml",
            }
            self.assertEqual({p.name for p in out.iterdir()}, expected_files)

            installer_yaml = (out / "tsunehimatoi.p2l.installer.yaml").read_text(encoding="utf-8")
            self.assertIn("PackageIdentifier: tsunehimatoi.p2l", installer_yaml)
            self.assertIn("winget-manifest.installer.1.28.0.schema.json", installer_yaml)
            self.assertIn("ManifestVersion: 1.28.0", installer_yaml)
            self.assertIn("InstallerType: inno", installer_yaml)
            self.assertIn("ProductCode: '{D4FE9F65-F78D-46BB-8927-24BE9617E4AC}_is1'", installer_yaml)
            self.assertNotIn("DisplayVersion:", installer_yaml)
            self.assertIn("Custom: /CURRENTUSER /MERGETASKS=\"addtopath\"", installer_yaml)
            self.assertIn("Custom: /ALLUSERS /MERGETASKS=\"addtopath\"", installer_yaml)
            self.assertIn("- p2l", installer_yaml)
            self.assertIn("- p2l-desktop", installer_yaml)
            self.assertIn("- p2l-cli", installer_yaml)
            self.assertIn("- p2l-mcp", installer_yaml)
            self.assertIn(x64_sha.upper(), installer_yaml)
            self.assertIn(arm64_sha.upper(), installer_yaml)

            en_locale = (out / "tsunehimatoi.p2l.locale.en-US.yaml").read_text(encoding="utf-8")
            self.assertIn("Moniker: p2l", en_locale)
            self.assertIn("PackageName: PSD2Live", en_locale)
            self.assertIn("- psd2live", en_locale)

    def test_rejects_missing_hashes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError):
                gm.generate_manifests("4.1.0", Path(tmp), x64_sha256=None, arm64_sha256=None)


if __name__ == "__main__":
    unittest.main()
