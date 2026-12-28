# Install TvPort

Choose the archive that matches the operating system and CPU of your computer. The IPK is always built for webOS TV. You can package on a computer with a different CPU from the TV.

Download the archive and `SHA256SUMS` from [the same release](https://github.com/KROU4/TvPort/releases/tag/v2.0.0). Run the commands below from the download directory. Use a fresh folder for each version to keep the runtime and JAR in sync.

## Windows

Check **Settings → System → About → System type**. Use `win-arm64` on ARM64 devices and `win-x64` on x64 devices.

```powershell
$file = 'tvport-2.0.0-win-x64.zip'
$hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant()
if ((Get-Content .\SHA256SUMS) -cnotcontains "$hash  $file") { throw 'Checksum mismatch' }
Expand-Archive -LiteralPath $file -DestinationPath .\tvport-bin
.\tvport-bin\tvport.cmd --version
.\tvport-bin\tvport.cmd inspect .\sample.apk --json
.\tvport-bin\tvport.cmd convert .\sample.apk --output .\out
```

## macOS

Use `osx-arm64` for Apple silicon and `osx-x64` for Intel Macs. Check **About This Mac** if you are unsure.

```sh
file=tvport-2.0.0-osx-arm64.tar.gz
grep -F "  $file" SHA256SUMS | shasum -a 256 -c - &&
  mkdir tvport-bin &&
  tar -xzf "$file" -C tvport-bin &&
  ./tvport-bin/tvport --version
```

## Linux

Run `uname -m`. Use `linux-x64` for `x86_64` or `linux-arm64` for `aarch64`. The bundled runtimes target glibc-based distributions. For other environments, try the JAR with a compatible local Java runtime.

```sh
file=tvport-2.0.0-linux-x64.tar.gz
grep -F "  $file" SHA256SUMS | sha256sum -c - &&
  mkdir tvport-bin &&
  tar -xzf "$file" -C tvport-bin &&
  ./tvport-bin/tvport --version
```

On either macOS or Linux, run these commands after extraction.

```sh
./tvport-bin/tvport inspect ./sample.apk --json
./tvport-bin/tvport convert ./sample.apk -o ./out
```

## Standalone JAR

Use Java 21 or newer with the desktop and XML modules. The JAR has no third-party library dependencies. Verify the SHA-256 digest of `tvport.jar` against the release checksum file. Use `Get-FileHash` in PowerShell, `shasum -a 256` on macOS or `sha256sum` on Linux.

```sh
java -version
java -jar tvport.jar --version
java -jar tvport.jar inspect sample.apk --json
java -jar tvport.jar convert sample.apk -o out --json
```

If the host blocks an unsigned launcher, follow your organization's software policy or [build from source](development.md). A checksum helps detect a damaged download. It does not authenticate the publisher.

## Install on an LG TV

The following steps use the separate [LG webOS CLI](https://webostv.developer.lge.com/develop/tools/cli-installation). You can inspect and convert an APK without a TV or a developer account.

1. Read the `outputPath` and `appId` fields from `convert --json`. Review the ID before installing, since the same ID can update an existing app.
2. Connect your computer and TV to the same network. Follow [LG's Developer Mode guide](https://webostv.developer.lge.com/develop/getting-started/developer-mode-app) to install Developer Mode, sign in and enable it. The TV will restart.
3. Run `ares-setup-device`, select `add` and create a profile named `mytv` with the TV's IP address, port `9922` and user `prisoner`.
4. Enable **Key Server** in Developer Mode. Run `ares-novacom --device mytv --getkey` and enter the passphrase shown on the TV.
5. Check connectivity, inspect the package, then install and launch it. Replace `PACKAGE.ipk` and `APP_ID` with the actual output path and ID.

```sh
ares-device --system-info --device mytv
ares-package -I "PACKAGE.ipk"
ares-install --device mytv "PACKAGE.ipk"
ares-launch --device mytv APP_ID
```

Check first launch, navigation with the directional pad, Back, network access and any media controls. If the interface is blank, check the selected web root, required scripts and the TV browser's capabilities.

To remove the development installation, run `ares-install --device mytv --remove APP_ID`. Developer Mode sessions expire. See [LG's instructions for extending the session](https://webostv.developer.lge.com/develop/getting-started/developer-mode-app) and the [CLI reference](https://webostv.developer.lge.com/develop/tools/cli-dev-guide).
