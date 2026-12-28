# Development

TvPort uses the Java standard library. The build, packaging and test scripts use the Python standard library. No Maven, Gradle, Android SDK, TV connection or signing key is required.

## Local build

Install a full JDK 21 or newer and Python 3.12. Make `java`, `javac`, `jar`, `jlink` and `python` available on PATH. The build scripts prefer `JAVA_HOME` if set. Use the same JDK on PATH for the tests. On systems where Python is named `python3`, substitute it in the commands.

```sh
git clone https://github.com/KROU4/TvPort.git
cd TvPort
python scripts/build.py
java -jar build/tvport.jar --version
python -m unittest discover -s Tests -p "test_*.py" -v
```

The build targets Java 21. The test suite creates temporary synthetic archives, runs the public CLI and independently reads the resulting ar members, gzip streams, tar records, JSON and PNG files. It checks XML and binary AXML, asset selection, browser dependencies, unsafe inputs, output collisions, options and exit codes. The native tests generate small DEX programs and resource tables, then inspect the translated code and exercise the resulting pages when a supported headless browser is available.

## Build a distribution

Run the following command on the target OS with a JDK matching the machine's architecture. Substitute the host RID from the table.

```sh
python scripts/package.py --rid linux-x64
```

| Host | x64 | ARM64 |
| --- | --- | --- |
| Windows | `win-x64` | `win-arm64` |
| Linux | `linux-x64` | `linux-arm64` |
| macOS | `osx-x64` | `osx-arm64` |

The script builds a fresh JAR, creates a runtime with `jlink`, checks the launcher from a path containing spaces and writes a ZIP or tar.gz under `artifacts/`. Cross-compilation is disabled. To smoke-test a distribution, extract it into an empty directory and invoke its launcher with `--version`, `inspect` and `convert`.

## Code map

| File under `src/main/java/tvport/` | Responsibility |
| --- | --- |
| `Main.java` | Command parsing, exit codes and output |
| `Analysis.java` | Inspection result shared by both commands |
| `ZipMetadata.java` | Central directory checks, including Unix file types |
| `AndroidManifest.java` | XML and AXML parsing |
| `AndroidResources.java` | Resource table, launcher XML and layout decoding |
| `DexFile.java`, `DexInstructions.java` | Read DEX records, validate branches and lower register instructions |
| `NativeCompiler.java`, `AndroidApi.java` | Reachability, dispatch and supported framework calls |
| `NativePackage.java` | Link translated methods, resources and the JavaScript runtime |
| `HostedApp.java` | Parse the configured HTTPS client and create its launch files |
| `Converter.java` | Asset selection, dependency checks, URL rewriting and navigation |
| `Ipk.java` | Metadata, icons, compressed tar archives and IPK publication |
| `Json.java` | JSON escaping and serialization |

The interpreter lives in `src/main/resources/tvport/runtime.js`. Keep the Java API list and runtime behavior in sync. Add positive and negative fixtures when expanding instruction or framework support. Exercise callbacks in a browser and inspect the resulting UI.

```mermaid
flowchart TD
    IPK[IPK / ar] --> Marker[debian-binary]
    IPK --> Control[control.tar.gz]
    IPK --> Data[data.tar.gz]
    Control --> Fields[Package fields]
    Data --> Apps[usr/palm/applications/ID]
    Data --> Packages[usr/palm/packages/ID]
    Apps --> Web[Web files and icons]
    Apps --> Info[appinfo.json]
    Packages --> PInfo[packageinfo.json]
```

## Release checks

The [CI workflow](../.github/workflows/ci.yml) builds, tests, packages and invokes the extracted launcher on each target. The Linux x64 job also uploads the portable JAR. Publish only verified outputs from the same commit, together with a SHA-256 manifest. Check that the release and tag point to that commit.

Use synthetic fixtures when submitting a regression test. Keep APKs, generated IPKs, adapter directories, credentials, private URLs and device identifiers outside the repository.
