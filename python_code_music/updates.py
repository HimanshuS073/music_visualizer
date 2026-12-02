"""GitHub updates for the portable desktop builds."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import threading
from urllib.request import Request, urlopen

REPO = "HimanshuS073/music_visualizer"
API = f"https://api.github.com/repos/{REPO}/releases?per_page=30"


def release_asset(releases, installed, filename):
    candidates = []
    for release in releases:
        tag = release.get("tag_name", "")
        if not re.fullmatch(r"v\d+\.\d+\.\d+", tag) or release.get("draft") or release.get("prerelease"):
            continue
        version = tuple(map(int, tag[1:].split(".")))
        if version <= installed:
            continue
        for asset in release.get("assets", []):
            url = f"https://github.com/{REPO}/releases/download/{tag}/{filename}"
            size = asset.get("size")
            if (asset.get("name") == filename and asset.get("state") == "uploaded"
                    and asset.get("browser_download_url") == url
                    and re.fullmatch(r"sha256:[a-f0-9]{64}", asset.get("digest") or "")
                    and type(size) is int and 0 < size <= 1024 ** 3):
                candidates.append((version, tag, asset))
    return max(candidates, key=lambda row: row[0], default=None)


def get(url):
    return urlopen(Request(url, headers={"User-Agent": "Music-Room-Desktop"}), timeout=20)


class DesktopUpdates:
    def __init__(self):
        marker = Path(__file__).resolve().parents[1] / "desktop-version.txt"
        self.installed = None
        self.asset = None
        self.result = None
        self.busy = False
        self.windows = os.name == "nt"
        self.executable = os.environ.get("MUSIC_ROOM_EXECUTABLE")
        if marker.is_file() and (self.windows or self.executable):
            version = marker.read_text().strip()
            if re.fullmatch(r"\d+\.\d+\.\d+", version):
                self.installed = tuple(map(int, version.split(".")))

    def start(self, request, install=False):
        if self.busy:
            raise ValueError("An update check or download is already running.")
        self.busy = True

        def work():
            try:
                self.result = (request, self.install() if install else self.check(), None)
            except Exception as exc:
                self.result = (request, None, str(exc))
        threading.Thread(target=work, daemon=True).start()

    def poll(self):
        if self.result is not None:
            result, self.result = self.result, None
            self.busy = False
            return result
        return None

    def check(self):
        if self.installed is None:
            return {"available": False}
        suffix = "windows-recommendations.exe" if self.windows else "linux-recommendations.run"
        with get(API) as response:
            releases = json.load(response)
        self.asset = release_asset(releases, self.installed, "music-player-" + suffix)
        return {"available": self.asset is not None, "version": self.asset[1] if self.asset else ""}

    def install(self):
        if self.asset is None:
            raise ValueError("Check for updates first.")
        _, tag, asset = self.asset
        if self.windows:
            target = Path(os.environ["LOCALAPPDATA"]) / "Music Room" / tag / asset["name"]
        else:
            target = Path(self.executable).resolve(strict=True)
        target.parent.mkdir(parents=True, exist_ok=True)
        digest = hashlib.sha256()
        received = 0
        with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as output:
            temporary = Path(output.name)
            try:
                with get(asset["browser_download_url"]) as response:
                    while chunk := response.read(1024 * 1024):
                        received += len(chunk)
                        if received > asset["size"]:
                            raise ValueError("The update is larger than expected.")
                        output.write(chunk)
                        digest.update(chunk)
                if received != asset["size"] or "sha256:" + digest.hexdigest() != asset["digest"]:
                    raise ValueError("Update verification failed.")
                output.close()
                if not self.windows:
                    temporary.chmod(target.stat().st_mode & 0o777)
                os.replace(temporary, target)
            finally:
                output.close()
                temporary.unlink(missing_ok=True)
        if self.windows:
            env = dict(os.environ, MUSIC_ROOM_UPDATE_TARGET=str(target))
            command = (
                "$ws = New-Object -ComObject WScript.Shell; "
                "$link = $ws.CreateShortcut((Join-Path ($ws.SpecialFolders.Item('Programs')) 'Music Room.lnk')); "
                "$link.TargetPath = $env:MUSIC_ROOM_UPDATE_TARGET; $link.Save()"
            )
            subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command],
                           env=env, check=True, timeout=20, creationflags=subprocess.CREATE_NO_WINDOW)
        return {"message": "Update installed. Open Music Room from your app launcher to use it."}
