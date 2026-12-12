#!/usr/bin/env python3
"""Mount the DMG and launch its bundled runtime from a path containing quotes and spaces."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time


def run(*args, **kwargs):
    return subprocess.run(args, check=True, text=True, timeout=120, **kwargs)


def run_hdiutil(*args, attempts=5):
    for attempt in range(1, attempts + 1):
        try:
            result = run("hdiutil", *args, capture_output=True)
            if result.stdout:
                print(result.stdout, end="")
            if result.stderr:
                print(result.stderr, file=sys.stderr, end="")
            return result
        except subprocess.CalledProcessError as exc:
            combined = (exc.stdout or "") + (exc.stderr or "")
            if "Resource temporarily unavailable" in combined and attempt < attempts:
                time.sleep(2 * attempt)
                continue
            if exc.stdout:
                print(exc.stdout, end="")
            if exc.stderr:
                print(exc.stderr, file=sys.stderr, end="")
            raise


def main():
    dmg = str(Path(sys.argv[1]).resolve())
    run_hdiutil("verify", dmg)
    with tempfile.TemporaryDirectory(prefix="psd2live-smoke-") as directory:
        mount = Path(directory) / "mount"
        mount.mkdir()
        run_hdiutil("attach", "-readonly", "-nobrowse", "-mountpoint", str(mount), dmg)
        try:
            app = Path(directory) / "A user's Mac" / 'PSD2Live "test".app'
            run("ditto", str(mount / "PSD2Live.app"), str(app))
            run("codesign", "--verify", "--deep", "--strict", str(app))
            runtime = app / "Contents/runtime/Contents/Home/lib/server/libjvm.dylib"
            assert runtime.is_file(), "bundled libjvm missing"
            executable = str(app / "Contents/MacOS/PSD2Live")
            env = dict(os.environ, JAVA_HOME="/nonexistent-jdk")
            for command in ("--help", "targets"):
                result = run(executable, command, env=env, capture_output=True)
                assert result.stdout.strip(), f"{command}: no output: {result.stderr}"
                print(result.stdout)
        finally:
            run_hdiutil("detach", str(mount))


if __name__ == "__main__":
    main()
