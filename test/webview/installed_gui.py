"""Launch an actual install4j distribution in a disposable CI desktop and require a WebUI browser login."""
import contextlib
import os
import pathlib
import plistlib
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import time


@contextlib.contextmanager
def installed(media, target):
    if sys.platform == "darwin":
        mount = target / "mount"
        mount.mkdir()
        subprocess.run(["hdiutil", "attach", "-readonly", "-nobrowse", "-mountpoint", mount, media], check=True)
        dest = target / "installation"
        try:
            installer, = mount.glob("* Installer.app")
            with (installer / "Contents/Info.plist").open("rb") as stream:
                stub = installer / "Contents/MacOS" / plistlib.load(stream)["CFBundleExecutable"]
            subprocess.run(["sudo", "-n", stub, "-q", "-dir", dest, "-Dinstall4j.logToStderr=true"],
                           check=True, timeout=240)
        finally:
            subprocess.run(["hdiutil", "detach", "-force", mount], check=True)
        apps = list(dest.rglob("*.app"))
        candidates = [app for app in apps if app.name in ("PeerBanHelper-GUI.app", "PeerBanHelper.app")]
        if len(candidates) != 1:
            raise AssertionError(f"Expected the installed PBH GUI among {[str(app.relative_to(dest)) for app in apps]}")
        app, = candidates
        with (app / "Contents/Info.plist").open("rb") as stream:
            name = plistlib.load(stream)["CFBundleExecutable"]
        yield app / "Contents/MacOS" / name, dest
    else:
        dest = target / "installation"
        install = [str(media)] if os.name == "nt" else ["sh", str(media)]
        subprocess.run([*install, "-q", "-dir", str(dest)], check=True, timeout=240)
        name = "PeerBanHelper-GUI" + (".exe" if os.name == "nt" else "")
        launcher, = dest.rglob(name)
        yield launcher, dest


def run():
    media, = [path for path in pathlib.Path(sys.argv[1]).rglob("*") if path.suffix in (".exe", ".sh", ".dmg")]
    target = pathlib.Path(tempfile.mkdtemp(prefix="pbh-installed-"))
    with installed(media.resolve(), target) as (launcher, installation):
        assert not list(installation.rglob("swt.jar*")), "SWT still present in installation"
        if os.name == "nt":
            loaders = list(installation.rglob("WebView2Loader.dll"))
            expected = "arm64" if os.environ["RUNNER_ARCH"] == "ARM64" else "x64"
            assert len(loaders) == 1 and loaders[0].parent.name == expected, loaders
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        data = target / "data"
        logs = data / "logs"
        flags = {"pbh.datadir": data, "pbh.logsdir": logs, "pbh.configdir": data / "config",
                 "pbh.serverAddress": "127.0.0.1", "pbh.port": port, "pbh.apiToken": secrets.token_hex(16),
                 "org.eclipse.swt.browser.EdgeDataDir": data / "browser"}
        with (target / "launcher.log").open("wb") as output:
            app = subprocess.Popen([str(launcher), *(f"-J-D{k}={v}" for k, v in flags.items())],
                                   stdout=output, stderr=subprocess.STDOUT,
                                   env={**os.environ, **({"INSTALL4J_LOG": "yes"} if sys.platform == "darwin" else {})})
            try:
                end = time.monotonic() + 120
                log = logs / "latest.log"
                while time.monotonic() < end:
                    text = log.read_text(encoding="utf-8", errors="replace") if log.is_file() else ""
                    if re.search(r"\[WebUI\].*(AppleWebKit|Chrome/|Safari/)", text):
                        print(f"PASS installed GUI and embedded browser login through {launcher.name} ({media.name})")
                        return
                    time.sleep(1)
                print("Launcher exit status:", app.poll(), "application log present:", log.is_file())
                if sys.platform == "darwin":
                    diagnostic = (target / "launcher.log").read_text(errors="replace")
                    diagnostic = diagnostic.replace(flags["pbh.apiToken"], "[redacted]")
                    print(re.sub(r"(?i)(silentLogin|token)=\S+", r"\1=[redacted]", diagnostic[-5000:]))
                    subprocess.run(["screencapture", "-x", "build/webview-test/failed-launcher.png"], timeout=10)
                if log.is_file():
                    # Print categories only. Startup messages can contain a login URL.
                    print("Errors:", re.findall(r"[\w.$]+(?:Exception|Error)", text)[-12:])
                raise AssertionError("Installed GUI did not register an authenticated browser login")
            finally:
                if app.poll() is None:
                    app.terminate()
                    try:
                        app.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        app.kill()
                        app.wait()


if __name__ == "__main__":
    run()
