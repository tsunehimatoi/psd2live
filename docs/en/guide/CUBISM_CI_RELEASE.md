<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CUBISM_CI_RELEASE.md) · **English** · [한국어](../../ko/guide/CUBISM_CI_RELEASE.md) · [日本語](../../ja/guide/CUBISM_CI_RELEASE.md)

# Cubism CI & Release Workflows

[Documentation](../README.md) · [Cubism Native Preview](CUBISM_SDK_SETUP.md)

This page documents the two GitHub Actions workflows in the repository: public CI (without the SDK) and optional Cubism preview packaging. It does not replace Live2D's license or authorize redistributing proprietary components.

## Two Workflows

| Workflow | File | Purpose |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | On `push` / `pull_request` to `master` (and `main`), runs `./gradlew test` on Linux, Windows, and macOS (x64 / arm64; x64 also runs `pluginBuildTest`), builds the native runtime, and verifies the packaged launcher and algorithm worker (macOS also builds and verifies the DMG). Does not download the Cubism SDK or set `PSD2LIVE_INCLUDE_CUBISM`. |
| **Release Cubism** | `.github/workflows/release-cubism.yml` | Triggered manually via `workflow_dispatch` or by pushing a `v*` tag. Packages Windows, Linux, and macOS x64/ARM64 builds and optionally creates a GitHub Release. Windows x64 and Linux fetch the SDK from a private source and compile the preview bridge; Windows ARM64 and macOS use built-in preview. |

## Public Repositories and SDK Leaks (Must Read)

**On a public repository, GitHub Release assets are visible to everyone by default.** Never attach `CubismSdkForNative-*.zip` to a Release in this public application repository.

The workflow fetches the SDK from a private source to build the preview bridge, while the public Release attaches only application installers, portable archives, and checksums. Configure the SDK source as follows:

1. Store the SDK zip in a **private sibling repository** under a prerelease or tag (for example `internal-sdk/cubism-5-r.5`), with the default asset name `CubismSdkForNative-5-r.5.zip`.
2. Set the repository variable `CUBISM_SDK_SOURCE_REPO` in this repository to that private repo (`owner/name`).
3. Set the secret `SDK_FETCH_TOKEN` to a PAT (or fine-grained token) with read access to Releases in that private repository. If unset, it falls back to `GITHUB_TOKEN`, which normally **cannot** read other private repositories.

Alternative: host the zip in another private storage service and adapt the workflow fetch step; the current implementation uses `gh release download`.

## Variables & Secrets

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `CUBISM_SDK_SOURCE_REPO` | Repository variable | Current repo (`github.repository`) | Repository hosting the SDK Release. **Must be set to a private repo for public app repositories.** |
| `CUBISM_SDK_RELEASE_TAG` | Repository variable | `internal-sdk/cubism-5-r.5` | Private SDK Release / tag name |
| `CUBISM_SDK_ASSET_NAME` | Repository variable | `CubismSdkForNative-5-r.5.zip` | Asset filename |
| `SDK_FETCH_TOKEN` | Secret | (falls back to `GITHUB_TOKEN`) | Token used to fetch from the private SDK repo |

## Environment Protection

The `build-windows`, `build-linux`, and `release` jobs use the GitHub Environment **`release-cubism`**. Create this environment under **Settings → Environments** with required reviewers and deployment branch restrictions so arbitrary collaborators cannot trigger SDK-bundled builds.

## Publishing a Release

Ensure the `release-cubism` environment, SDK source, and access token are configured first. Below, `<version>` denotes the target version such as `3.9.0`.

1. **Bump the version first.** Update `version` in `build.gradle.kts` (used by installers and `psd2live/version.properties`). Update the version in `cli.usage` across all four `Messages*.properties` files and add the latest version to all four `src/main/resources/whatsnew/<lang>.md` files (`VersionConsistencyTest` verifies these). Add an entry in `docs/zh/CHANGELOG.md` (and sync the other languages), and update `.github/release-notes.md` with Chinese first and English inside a collapsed `<details><summary>English</summary>` block. At release time, `.github/scripts/release_notes.py` appends the download section from the built assets. Commit and push.
2. Open **Actions → Release Cubism → Run workflow** and enter `<version>` (without a leading `v`).
3. Toggle `create_github_release` as needed (on by default; off produces workflow artifacts only). Check `prerelease` for preview releases so they are not marked as Latest.
4. Approve the `release-cubism` environment gate if required reviewers are configured, then wait for all platform builds to finish.
5. When release creation is enabled, the workflow creates or updates the GitHub Release for tag `v<version>` (marked as prerelease if checked) with these assets:
   - `PSD2Live-<version>-windows-x64-setup.exe`, `PSD2Live-<version>-windows-x64-portable.zip`
   - Bundled-ffmpeg variants of the above: `PSD2Live-<version>-windows-x64-setup-ffmpeg.exe`, `PSD2Live-<version>-windows-x64-portable-ffmpeg.zip`
   - `PSD2Live-<version>-windows-arm64-setup.exe`, `PSD2Live-<version>-windows-arm64-portable.zip`: Windows ARM64, without Cubism (Live2D does not ship Cubism Core for Windows ARM64) and without ffmpeg variants
   - `PSD2Live-<version>-linux-x64.deb`, `PSD2Live-<version>-linux-arm64.deb`, plus matching `PSD2Live-<version>-linux-x64.tar.gz` and `PSD2Live-<version>-linux-arm64.tar.gz`
   - `PSD2Live-<version>-macos-x86_64.dmg`, `PSD2Live-<version>-macos-arm64.dmg`, and `SHA256SUMS.txt`

   Versions `3.4.0` and earlier used legacy names (such as `PSD2Live-<version>.exe`, `-windows-x86_64-portable.zip`, `-linux-amd64.deb`).

You can also trigger the same workflow by pushing a `v<version>` tag. Use one trigger or the other—not both—to avoid running the build matrix twice.

To rebuild Cubism-enabled packages for an existing Release, run `workflow_dispatch` with the original version and enable `refresh_cubism`. After preparing the release notes, the workflow rebuilds Windows x64 and Linux packages from the original tag and updates their assets and checksums while keeping existing Windows ARM64 and macOS assets.

## Artifacts & Platform Notes

- Linux preview requires X11/GLX (including XWayland or `xvfb-run`). Pure Wayland and musl/Alpine are not supported. See [CUBISM_SDK_SETUP](CUBISM_SDK_SETUP.md).
- ARM64 packages have not been tested on physical hardware; when ARM64 assets are present, `release_notes.py` notes this caveat in the download section. Linux ARM64 uses the SDK's experimental Cubism Core.
- CI avoids brittle GUI smoke tests; Linux packaging checks that the `.deb` exists and is non-empty.
- Windows packages are built twice: the second pass sets `-Ppsd2live.ffmpegDir=<dir>` to bundle a pinned Gyan.dev ffmpeg essentials build (GPLv3, verified by SHA-256 and checked for video/GIF export encoders) along with its `LICENSE.txt` and `README.txt` into `resources/ffmpeg/`. Update both `FFMPEG_URL` and `FFMPEG_SHA256` in the workflow when upgrading ffmpeg. Linux packages do not bundle ffmpeg.
- **Windows Installer**: Built by `packageExe` with Inno Setup 6 (`packaging/windows/psd2live.iss`) from the app image. `ISCC.exe` is resolved via `-Ppsd2live.iscc`, the `ISCC` environment variable, or default install paths.
  - Installs for all users by default, with a dialog option or `/CURRENTUSER` for per-user install. Upgrades replace `app/` and `runtime/` in place while preserving user files in the install directory; ffmpeg and non-ffmpeg installers share the same AppId and can overwrite each other.
  - If a legacy 3.1.x or earlier MSI installation is detected, the installer migrates the directory and silently uninstalls the old MSI. Uninstalling offers an option to clear user data (runs `--clear-user-data`, or `/CLEARUSERDATA=1` via CLI). Install/uninstall logs are written to `%TEMP%\Setup Log *.txt`.
- Distribute Cubism-enabled application packages only within the scope permitted by Live2D's license. SDK archives, headers, libraries, and samples are for private build use only.

## License Reminder

The repository's bridge code is GPL. Live2D Cubism Core, Framework, and shaders are proprietary Live2D software—obtain them independently and comply with their license. See [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md).

[Local SDK Setup](CUBISM_SDK_SETUP.md) · [Native Scripts](../../../native/README.md)
