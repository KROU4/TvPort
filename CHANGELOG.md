# Changelog

## 2.0.0

- Built the command-line tool in Java 21 with a portable JAR and self-contained Windows, macOS and Linux distributions for x64 and ARM64.
- Added APK inspection for binary and text manifests, configurable asset roots and explicit local web adapters.
- Added local dependency checks, URL adjustment, directional focus navigation and standalone webOS IPK packaging.
- Added machine-readable output, separate exit codes for usage and unsupported inputs, and collision-safe output filenames.
- Added synthetic integration tests and a six-target build workflow.

### Migration

Use `tvport.cmd` on Windows, `./tvport` on macOS and Linux, or `java -jar tvport.jar`. Existing scripts can still use `--convert APK DIRECTORY`. For a frontend stored outside the APK, pass `--adapter DIRECTORY` explicitly. Review the generated application ID before updating an existing TV installation.
