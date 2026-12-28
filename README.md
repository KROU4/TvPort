[![TvPort packages compatible APK web assets for webOS TV](docs/tvport.png)](https://krou4.github.io/TvPort/)

[![CI](https://github.com/KROU4/TvPort/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/KROU4/TvPort/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/KROU4/TvPort)](https://github.com/KROU4/TvPort/releases/latest)
[![License](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

TvPort is a Java command-line tool that converts compatible Android APKs into **standalone LG webOS TV packages**. It can translate a subset of Android Activity code, package embedded web assets or launch an HTTPS client declared in the APK. Run `inspect` to see which path applies.

**Native support is experimental.** TvPort translates supported DEX instructions and Android resources into a program that runs inside the IPK. No per-app adapter is required. The runtime covers basic views, input, preferences and VideoView. Complex Android frameworks, JNI libraries and system services remain outside its scope. [See the supported subset](docs/compatibility.md#android-activities).

[Overview](https://krou4.github.io/TvPort/) · [Download](https://github.com/KROU4/TvPort/releases/latest) · [Install and run](docs/installation.md) · [Compatibility](docs/compatibility.md) · [Build and test](docs/development.md) · [Changelog](CHANGELOG.md)

## Quick start

Download the archive for your system and extract it into an empty directory. Each archive includes its own Java runtime. Keep the launcher, `tvport.jar` and `runtime` together.

| Platform | Intel / AMD x64 | ARM64 |
| --- | --- | --- |
| Windows | [ZIP](https://github.com/KROU4/TvPort/releases/download/v2.1.0/tvport-2.1.0-win-x64.zip) | [ZIP](https://github.com/KROU4/TvPort/releases/download/v2.1.0/tvport-2.1.0-win-arm64.zip) |
| macOS | [Intel](https://github.com/KROU4/TvPort/releases/download/v2.1.0/tvport-2.1.0-osx-x64.tar.gz) | [Apple silicon](https://github.com/KROU4/TvPort/releases/download/v2.1.0/tvport-2.1.0-osx-arm64.tar.gz) |
| Linux | [tar.gz](https://github.com/KROU4/TvPort/releases/download/v2.1.0/tvport-2.1.0-linux-x64.tar.gz) | [tar.gz](https://github.com/KROU4/TvPort/releases/download/v2.1.0/tvport-2.1.0-linux-arm64.tar.gz) |

Already have Java 21 or newer? Use the [standalone JAR](https://github.com/KROU4/TvPort/releases/download/v2.1.0/tvport.jar) on any supported JVM. Check your download against [SHA256SUMS](https://github.com/KROU4/TvPort/releases/download/v2.1.0/SHA256SUMS).

### Windows PowerShell

```powershell
.\tvport.cmd inspect .\sample.apk --json
.\tvport.cmd convert .\sample.apk -o .\out
```

### macOS and Linux

```sh
./tvport inspect ./sample.apk --json
./tvport convert ./sample.apk -o ./out
```

### Java

```sh
java -jar tvport.jar inspect sample.apk --json
java -jar tvport.jar convert sample.apk -o out
```

Replace `sample.apk` with your own input. Check `mode` and `details` after inspection. Successful conversion prints the IPK path. Follow the [TV installation guide](docs/installation.md#install-on-an-lg-tv) when you are ready to test. TvPort runs locally and never connects to the TV.

## How conversion works

```mermaid
flowchart TD
    APK[APK file] --> Validate[Check ZIP paths and limits]
    Validate --> Manifest[Read Android XML or binary AXML]
    Manifest --> Choice{Adapter supplied?}
    Choice -->|Yes| Adapter[Read your local web frontend]
    Choice -->|No| Config{Explicit hosted client?}
    Config -->|Yes| Hosted[Check HTTPS destination]
    Hosted --> Metadata
    Config -->|No| Assets{Embedded web entry?}
    Assets -->|No| Native[Resolve launcher, DEX methods and resources]
    Native --> Supported{Supported calls and layouts?}
    Supported -->|Yes| Runtime[Bundle program and TV runtime]
    Supported -->|No| Stop
    Runtime --> Metadata
    Adapter --> Check{Compatible web resources?}
    Assets -->|Yes| Check
    Check -->|No| Stop[Explain the problem and stop]
    Check -->|Yes| Prepare[Adjust links and add focus navigation]
    Prepare --> Metadata[Write webOS metadata and icons]
    Metadata --> IPK[Build IPK locally]
```

| Inspection mode | What it means | Next step |
| --- | --- | --- |
| `Native` | A supported Activity was translated from DEX. | Test startup, input and any media or lifecycle behavior. |
| `Hosted` | The APK specifies an HTTPS web client. | Check the destination and network access. The service must stay online. |
| `Web` | The selected APK directory passed static checks. | Convert it and verify behavior on your target TV. |
| `Adapter` | You supplied a separate web frontend. The APK provides identity and version information. | Check the adapter directory before packaging. |
| `Unsupported` | No supported launch path was found or a required feature is unavailable. | Read `details` and check the [compatibility guide](docs/compatibility.md). |

## CLI reference

```text
tvport inspect <apk> [--web-root <path> | --adapter <directory>] [--json]
tvport convert <apk> [-o <directory>] [--web-root <path> | --adapter <directory>] [--json]
tvport --version
tvport --help
```

- `--web-root assets/site` selects a directory **inside** the APK. Supply the same option to both commands.
- `--adapter ./frontend` packages the **local** directory you provide. It must contain a working web application. TvPort does not generate that frontend.
- `-o` or `--output` chooses the destination. The default is the APK's directory. Existing files are preserved by adding a numeric suffix.
- `--json` writes a single result object to stdout or an error object to stderr. Success fields are `packageName`, `version`, `title`, `appId`, `mode` and `details`. Conversion also returns `outputPath`.
- `tvport --convert <apk> <directory>` remains available for scripts using the older spelling.

| Exit code | Meaning |
| --- | --- |
| 0 | Inspection completed or conversion succeeded. Inspect the mode even when the exit code is zero. |
| 1 | File access, input validation or packaging failed. |
| 2 | Invalid command or options. |
| 3 | Conversion is unsupported. No IPK was produced. |

## Testing and privacy

CI builds the tool and exercises synthetic APK fixtures on six OS and architecture combinations. Static analysis cannot verify playback, remote APIs, device-specific codecs or every remote-control interaction. Test the final package before relying on it.

Only process software you trust and have permission to adapt. The generated app can execute scripts and contact remote services when launched. Keep input files, adapters, generated packages and credentials out of bug reports.

## Contributing

See the [contribution guide](CONTRIBUTING.md) to submit a fix or request a feature. Please report vulnerabilities privately through the [security policy](SECURITY.md).

## License

[MIT](LICENSE) covers TvPort. Bundled Java runtimes carry their own license notices under `runtime/legal`. You retain responsibility for the content you package.
