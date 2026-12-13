#!/usr/bin/env python3
"""Verify bundled algorithm plugin manifests/JARs and export a project with the relocated launcher."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile


def app_paths(app):
    # Accept Compose app images and the final macOS Swift-shell bundle.
    if (app / "Contents").is_dir():
        return app / "Contents/app", app / "Contents/runtime/Contents/Home/bin/java", app / "Contents/MacOS/PSD2Live"
    if (app / "lib/app").is_dir():
        return app / "lib/app", app / "lib/runtime/bin/java", app / "bin/PSD2Live"
    return app / "app", app / "runtime/bin/java.exe", app / "PSD2Live.exe"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def check_worker(app, directory, *, verify_export=False):
    jars, java, launcher = app_paths(app)
    assert java.is_file(), f"Packaged runtime launcher is missing: {java}"
    assert launcher.is_file(), f"Packaged app launcher is missing: {launcher}"
    directory.mkdir()

    # Build SHA-256 index of all packaged runtime JARs (mirrors BundledAlgorithmArtifacts).
    jar_paths = sorted(jars.glob("*.jar"))
    jars_by_sha = {sha256_file(p): p for p in jar_paths}

    manifests = []
    embedded_files = set()
    for path in jar_paths:
        with zipfile.ZipFile(path) as jar:
            names = set(jar.namelist())
            if "algorithm-plugins/index.txt" not in names:
                continue
            slugs = [line.strip() for line in jar.read("algorithm-plugins/index.txt").decode("utf-8").splitlines() if line.strip()]
            assert slugs, f"Empty algorithm-plugins/index.txt in {path}"
            for slug in slugs:
                manifest_entry = f"algorithm-plugins/{slug}/plugin.json"
                assert manifest_entry in names, f"Missing {manifest_entry} in {path}"
                manifests.append((slug, json.loads(jar.read(manifest_entry).decode("utf-8"))))
            embedded_files = names
            break

    assert manifests, f"No bundled algorithm plugin index found in {jars}"
    for slug, manifest in manifests:
        for rel_name, expected_sha in manifest.get("files", {}).items():
            in_pkg = f"algorithm-plugins/{slug}/{rel_name}" in embedded_files
            in_shared = f"algorithm-plugins/shared/{rel_name}" in embedded_files
            in_classpath = expected_sha.lower() in jars_by_sha
            assert in_pkg or in_shared or in_classpath, (
                f"Bundled plugin '{slug}' references missing file '{rel_name}' (sha256={expected_sha}) in {jars}"
            )
    print(f"{ascii(str(app))}: verified {len(manifests)} bundled algorithm plugin manifests and JAR digests")

    if verify_export:
        home = directory / "home"
        home.mkdir()
        empty_path = directory / "empty-path"
        empty_path.mkdir()
        env = dict(os.environ)
        for key in ("_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
            env.pop(key, None)
        env.update(
            JAVA_HOME=str(directory / "nonexistent-jdk"),
            PATH=str(empty_path),
            JAVA_TOOL_OPTIONS=f'-Duser.home="{home}" -Djava.util.prefs.userRoot="{home / "prefs"}"',
        )
        for args in (("--help", "--lang", "en"), ("targets", "--lang", "en")):
            result = subprocess.run(
                [str(launcher), *args],
                cwd=directory,
                env=env,
                capture_output=True,
                timeout=60,
            )
            stdout = result.stdout.decode("utf-8", errors="replace")
            stderr = result.stderr.decode("utf-8", errors="replace")
            assert result.returncode == 0, f"Packaged launcher {args} exited {result.returncode}:\n{stderr}\n{stdout}"
            if args[0] == "--help":
                assert "--input" in stdout, stdout
            else:
                targets = {line.split()[0] for line in stdout.splitlines() if line and not line[0].isspace()}
                assert {"cmo3", "moc3", "p2lrt"} <= targets, targets
        print("Packaged launcher ran CLI commands from a relocated Unicode path")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("app", type=Path, help="Packaged PSD2Live app directory (or PSD2Live.app on macOS)")
    args = parser.parse_args()
    app = args.app.resolve()
    with tempfile.TemporaryDirectory(prefix="psd2live-worker-") as directory:
        directory = Path(directory)
        check_worker(app, directory / "worker")
        # Copy the image to exercise executable and JAR paths with spaces, apostrophes and Unicode.
        relocated = directory / "A user's 模型 한글" / app.name
        shutil.copytree(app, relocated, symlinks=True)
        check_worker(relocated, directory / "relocated worker 模型", verify_export=True)


if __name__ == "__main__":
    main()
