import hashlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from python_code_music.updates import DesktopUpdates, REPO, release_asset


class DesktopUpdateTest(unittest.TestCase):
    def test_only_newer_stable_release_with_expected_asset_is_offered(self):
        filename = "music-player-linux-recommendations.run"

        def release(tag, **flags):
            return dict(tag_name=tag, assets=[dict(
                name=filename, size=3, state="uploaded", digest="sha256:" + "a" * 64,
                browser_download_url=f"https://github.com/{REPO}/releases/download/{tag}/{filename}",
            )], **flags)

        releases = [release("v0.2.7"), release("v0.2.10"), release("v0.2.9"),
                    release("v0.3.0", draft=True), release("v0.4.0", prerelease=True),
                    release("android-v1.20")]
        self.assertEqual(release_asset(releases, (0, 2, 7), filename)[1], "v0.2.10")
        releases[1]["assets"][0]["browser_download_url"] = "https://example.com/installer"
        self.assertEqual(release_asset(releases, (0, 2, 7), filename)[1], "v0.2.9")
        self.assertIsNone(release_asset(releases, (0, 2, 9), filename))

    def test_linux_replacement_requires_matching_size_and_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / "music-player.run"
            target.write_bytes(b"old")
            target.chmod(0o755)
            updater = DesktopUpdates()
            updater.windows = False
            updater.executable = str(target)
            updater.asset = ((0, 2, 8), "v0.2.8", dict(
                browser_download_url="https://example.com/installer", size=3,
                digest="sha256:" + hashlib.sha256(b"new").hexdigest(),
            ))
            with patch("python_code_music.updates.get", return_value=io.BytesIO(b"bad")):
                with self.assertRaises(ValueError):
                    updater.install()
            self.assertEqual(target.read_bytes(), b"old")
            with patch("python_code_music.updates.get", return_value=io.BytesIO(b"new")):
                updater.install()
            self.assertEqual(target.read_bytes(), b"new")
            self.assertTrue(target.stat().st_mode & 0o100)
            self.assertEqual(list(Path(directory).iterdir()), [target])
