# WinGet Packaging (`tsunehimatoi.p2l`)

This directory contains the manifest generator for publishing **PSD2Live** to [`microsoft/winget-pkgs`](https://github.com/microsoft/winget-pkgs) under PackageIdentifier `tsunehimatoi.p2l` (`Moniker: p2l`).

## Package Design

- **PackageIdentifier**: `tsunehimatoi.p2l` (allows `winget install p2l` and `winget install tsunehimatoi.p2l`)
- **InstallerType**: `inno` (x64 & arm64 standard installers; both `user` and `machine` scopes)
- **Silent PATH Registration**: passes `/MERGETASKS="addtopath"` so `{app}\bin` (`p2l.exe`, `p2l-desktop.exe`, `p2l-cli.exe`, `p2l-mcp.exe`, `psd2live.cmd`) is available immediately after `winget install p2l`.
- **ARP Matching**: `AppsAndFeaturesEntries` matches `DisplayName: PSD2Live` and Inno Setup `ProductCode: '{D4FE9F65-F78D-46BB-8927-24BE9617E4AC}_is1'`.

## Generate & Validate Locally

From an existing GitHub Release (reads `SHA256SUMS.txt` automatically):

```powershell
python packaging/winget/generate_manifests.py --version <version> --from-release --validate
```

From a local build (offline validation before publishing):

```powershell
python packaging/winget/generate_manifests.py `
  --version <version> `
  --x64-exe build/compose/binaries/main/exe/PSD2Live-<version>.exe `
  --output-dir build/winget/manifests `
  --validate
```

## First-Time Submission to `microsoft/winget-pkgs`

1. Publish a GitHub Release (`v<version>`) containing the Windows `x64` and `arm64` Inno Setup installers with `{app}\bin\p2l*.exe`.
2. Run `python packaging/winget/generate_manifests.py --version <version> --from-release --validate`.
3. Copy `packaging/winget/manifests/t/tsunehimatoi/p2l/<version>/` into your fork of `microsoft/winget-pkgs` under `manifests/t/tsunehimatoi/p2l/<version>/` and open a PR (`New package: tsunehimatoi.p2l version <version>`).
4. Once the initial package is merged, set repository variable `WINGET_PUBLISH_ENABLED=true` and secret `WINGET_TOKEN` (PAT with `public_repo` scope on your fork) so `.github/workflows/release.yml` opens update PRs automatically on future releases.
