"""Unit tests for dependency resolution, retry behavior, and release preparation."""
from email.message import Message
import importlib.util
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.error


SPEC = importlib.util.spec_from_file_location(
    "update_dependencies",
    Path(__file__).resolve().parent / "update-dependencies.py",
)
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


class UpdateDependenciesTest(unittest.TestCase):
    def setUp(self):
        MOD.read.cache_clear()

    def test_read_retries_http_429_and_caches(self):
        headers = Message()
        headers["Retry-After"] = "0"
        err = urllib.error.HTTPError("https://example.test/meta.xml", 429, "Too Many Requests", headers, None)
        ok_resp = mock.MagicMock()
        ok_resp.__enter__.return_value.read.return_value = b"<metadata/>"
        with mock.patch("urllib.request.urlopen", side_effect=[err, ok_resp]) as mocked:
            self.assertEqual(MOD.read("https://example.test/meta.xml"), b"<metadata/>")
            self.assertEqual(MOD.read("https://example.test/meta.xml"), b"<metadata/>")
            self.assertEqual(mocked.call_count, 2)

    def test_update_settings_plugins_updates_foojay(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            settings = root / "settings.gradle.kts"
            settings.write_text('plugins {\n    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"\n}\n')
            xml = b"<metadata><versioning><versions><version>1.0.0</version><version>1.1.0</version></versions></versioning></metadata>"
            cwd = os.getcwd()
            try:
                os.chdir(root)
                changes = []
                with mock.patch.object(MOD, "read", return_value=xml) as mocked_read:
                    MOD.update_settings_plugins(changes)
                mocked_read.assert_called_once_with(
                    "https://plugins.gradle.org/m2/org/gradle/toolchains/foojay-resolver-convention/org.gradle.toolchains.foojay-resolver-convention.gradle.plugin/maven-metadata.xml"
                )
                self.assertIn('version "1.1.0"', settings.read_text())
                self.assertEqual(changes, ["org.gradle.toolchains.foojay-resolver-convention: 1.0.0 -> 1.1.0"])
            finally:
                os.chdir(cwd)

    def test_update_catalog_resolves_plugins_and_google_groups(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / ".github/workflows").mkdir(parents=True)
            (root / ".github/workflows/ci.yml").write_text("--install 'cmdline-tools;24.0'\nln -s 24.0 \n")
            (root / "gradle").mkdir()
            toml = root / "gradle/libs.versions.toml"
            toml.write_text(
                '[versions]\n'
                'android-compileSdk = "37"\n'
                'android-compileSdkMinor = "2"\n'
                'android-minSdk = "24"\n'
                'android-targetSdk = "37"\n'
                'android-ndk = "30.0.16248370"\n'
                'agp = "9.5.3"\n'
                'ksp = "2.3.15"\n'
                'custom-plugin = "1.0.0"\n'
                '\n[libraries]\n'
                'play-review = { group = "com.google.android.play", name = "review", version.ref = "custom-plugin" }\n'
                '\n[plugins]\n'
                'example-plugin = { id = "com.example.plugin", version.ref = "custom-plugin" }\n'
            )

            repo_xml = (
                b'<metadata>'
                b'<remotePackage path="cmdline-tools;24.0"><channelRef ref="channel-0"/></remotePackage>'
                b'<remotePackage path="ndk;30.0.16248370"><channelRef ref="channel-0"/></remotePackage>'
                b'<remotePackage path="platforms;android-37.2"><channelRef ref="channel-0"/></remotePackage>'
                b'</metadata>'
            )

            def fake_read(url):
                if "repository2-3.xml" in url:
                    return repo_xml
                if "com/android/tools/build/gradle" in url:
                    return b"<metadata><versioning><versions><version>9.5.3</version></versions></versioning></metadata>"
                if "com/google/devtools/ksp" in url:
                    return b"<metadata><versioning><versions><version>2.3.15</version></versions></versioning></metadata>"
                if url.startswith("https://dl.google.com/dl/android/maven2/com/google/android/play/review"):
                    return b"<metadata><versioning><versions><version>1.2.0</version></versions></versioning></metadata>"
                raise AssertionError(f"Unexpected URL: {url}")

            cwd = os.getcwd()
            try:
                os.chdir(root)
                changes = []
                with mock.patch.object(MOD, "read", side_effect=fake_read):
                    MOD.update_catalog(changes)
                self.assertIn('custom-plugin = "1.2.0"', toml.read_text())
                self.assertEqual(changes, ["custom-plugin: 1.0.0 -> 1.2.0"])
            finally:
                os.chdir(cwd)

    def test_update_rust_checks_build_dependencies_lowercase(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "native/adblock-jni").mkdir(parents=True)
            (root / "rust-toolchain.toml").write_text('[toolchain]\nchannel = "1.100.1"\n')
            cargo = root / "native/adblock-jni/Cargo.toml"
            cargo.write_text('[dependencies]\njni = "0.22.4"\n[build-dependencies]\nCC = "1.0.0"\n')

            def fake_read(url):
                if "channel-rust-stable.toml" in url:
                    return b'[pkg.rust]\nversion = "1.100.1 (abc 2026-12-01)"\n'
                if url == "https://index.crates.io/3/j/jni":
                    return b'{"vers":"0.22.4","yanked":false}\n'
                if url == "https://index.crates.io/2/cc":
                    return b'{"vers":"1.2.0","yanked":false}\n{"vers":"2.0.0","yanked":true}\n'
                raise AssertionError(f"Unexpected URL: {url}")

            cwd = os.getcwd()
            try:
                os.chdir(root)
                changes = []
                with mock.patch.object(MOD, "read", side_effect=fake_read), mock.patch("subprocess.run"):
                    MOD.update_rust(changes)
                self.assertIn('CC = "1.2.0"', cargo.read_text())
                self.assertEqual(changes, ["crate CC: 1.0.0 -> 1.2.0"])
            finally:
                os.chdir(cwd)

    def test_prepare_release_bumps_version_and_prepends_notes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "app").mkdir()
            gradle = root / "app/build.gradle.kts"
            gradle.write_text('    defaultConfig {\n        versionCode = 137\n        versionName = "3.1.3"\n    }\n')
            notes = root / "RELEASE_NOTES.md"
            notes.write_text("# VireoLumaTV 3.1.2\n\nAnterior.\n")
            summary = root / "summary.txt"
            summary.write_text("agp: 9.5.3 -> 9.6.0\nRust: 1.100.1 -> 1.101.0\n")
            cwd = os.getcwd()
            try:
                os.chdir(root)
                with mock.patch("sys.stdout", new_callable=io.StringIO):
                    new_ver = MOD.prepare_release(str(summary))
                self.assertEqual(new_ver, "3.1.4")
                self.assertIn("versionCode = 138", gradle.read_text())
                self.assertIn('versionName = "3.1.4"', gradle.read_text())
                updated_notes = notes.read_text()
                self.assertTrue(updated_notes.startswith("# VireoLumaTV 3.1.4\n"))
                self.assertIn("- agp: 9.5.3 -> 9.6.0", updated_notes)
                self.assertIn("# VireoLumaTV 3.1.2", updated_notes)
            finally:
                os.chdir(cwd)


if __name__ == "__main__":
    unittest.main()
