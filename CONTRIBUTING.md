# Contributing to TvPort

Contributions to the Java CLI, its packaging scripts, tests and documentation are welcome.

## Report a problem or request a feature

Read the [compatibility guide](docs/compatibility.md) first. Use the bug report form for reproducible defects and the feature request form to propose changes. Report suspected security vulnerabilities privately using the [security policy](SECURITY.md).

For a bug report, include the TvPort version, host OS and architecture, command, exit code, relevant sanitized output, and a minimal synthetic example that reproduces the problem. For compatibility issues, explain whether the problem occurs during inspection, conversion or use on the TV. Include the webOS version if relevant.

Describe how a reviewer can recreate the example using dummy manifest metadata and small, original web resources. Keep APKs, IPKs, real application or adapter files, credentials, personal data and private identifiers out of issues and pull requests.

## Build and test

Install a full JDK 21 or newer and Python 3.12. See the [development guide](docs/development.md) for environment setup, source layout and platform packaging.

Run these commands from the repository root.

```sh
python scripts/build.py
java -jar build/tvport.jar --version
python Tests/test_cli.py
```

The tests exercise the public CLI with temporary synthetic fixtures. For launcher or distribution changes, also build and smoke-test the distribution for your host as described in the development guide.

## Submit a pull request

- Keep changes focused and follow existing Java and Python conventions.
- Add a synthetic regression test for behavior changes and fixes when applicable.
- Preserve documented command options, exit codes and JSON output unless the change explicitly updates the contract.
- Update the relevant documentation when usage or compatibility changes.
- Describe the behavior you changed, the verification you ran and any remaining limitations.

The [CI workflow](.github/workflows/ci.yml) builds, tests and packages TvPort on Windows, Linux and macOS for both x64 and ARM64.
