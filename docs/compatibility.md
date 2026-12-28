# Compatibility guide

An APK can contain an entire web app, a few support pages, or only an Android UI. Inspection searches for usable assets and identifies common blockers. It cannot prove that a page is the intended interface or that every feature works on a specific TV.

## Identify the application type

```mermaid
flowchart LR
    Inspect[Inspect APK] --> Mode{Mode}
    Mode -->|Web| Review[Check the detected directory]
    Mode -->|Unsupported| Check{Another web root?}
    Check -->|Yes| Select[Inspect with --web-root]
    Check -->|No| Frontend{Have a web frontend?}
    Frontend -->|Yes| Local[Inspect with --adapter]
    Frontend -->|No| Stop[Port the Android UI separately]
    Mode -->|Adapter| Review
    Select --> Review
    Local --> Review
    Review --> Test[Convert and test the IPK]
```

### Embedded web assets

TvPort looks for `index.html` or `index.htm` in these directories, in order.

1. `assets/www/`
2. `assets/public/`
3. `assets/web/`
4. `assets/dist/`
5. `assets/wwwroot/`
6. `assets/app/`
7. `assets/`

Use a specific root for a different layout or when multiple frontends exist. Keep the path relative to the APK and use forward slashes.

```sh
java -jar tvport.jar inspect sample.apk --web-root assets/site --json
java -jar tvport.jar convert sample.apk --web-root assets/site -o out
```

The converter copies the selected tree. It adjusts recognized root-relative references and `file:///android_asset/` links in HTML and CSS when they resolve to packaged files. It inserts an inline directional navigation handler in the entry page. Text controls retain their default arrow-key behavior. A restrictive content security policy may disable the handler.

### Local adapter

Use a dedicated directory containing a complete, built web frontend. Place `index.html` or `index.htm` at its root. Keep source trees, configuration secrets, account tokens, build caches and output packages outside that directory. Its entire file tree is eligible for packaging.

```sh
java -jar tvport.jar inspect sample.apk --adapter ./frontend --json
java -jar tvport.jar convert sample.apk --adapter ./frontend -o out
```

In this mode, the APK supplies the package name, title and version. All interface logic comes from your directory. The resulting app is as capable as that web implementation. No adapters are bundled or fetched. The adapter is responsible for handling the TV Back key.

## What can block conversion?

| Symptom | Reason or action |
| --- | --- |
| No matching entry point | Check alternate roots. A native UI needs a web implementation. |
| Android or plugin bridge | Replace required Android calls with web equivalents. A narrow guarded clipboard pattern with a browser fallback is accepted. |
| Local `/api/` request | Use a web-accessible backend that accepts requests from the deployed app. |
| Missing local script | Include the referenced file and check case, relative paths and the first HTML base URL. |
| Invalid archive or unsafe path | Supply a single, intact APK. Avoid links, duplicate paths and ambiguous names. |
| Package created but content fails to load | Check dynamic imports, browser support, network permissions, authentication, cookies and the TV's developer console. |
| Video playback fails | Verify the media container, codecs, delivery protocol and rights-management requirements on the actual device. |

Static checks use recognizable patterns. Dynamic code can escape detection and unused resources can trigger a refusal. TvPort does not execute the APK, emulate Android, translate DEX or JNI, remove DRM, run a local backend or validate the Android publisher's signature.

## Package details

- The manifest can be Android binary XML or ordinary XML. Unresolved label references fall back to the package name.
- The webOS ID combines a normalized Android package name with a short SHA-256 suffix. Versions of the same Android package share an ID across both modes.
- The IPK version uses up to three leading numeric components, filling missing components with zero. A version without a numeric prefix maps to `1.0.0`.
- TvPort generates `appinfo.json` and `packageinfo.json`. Use valid 80 × 80 and 130 × 130 PNGs named `icon.png` and `largeIcon.png` to provide your own icons. The packager can generate fallback icons.
- The input limit is 512 MiB for both the APK file and the sum of expanded entries. The entry limit is 50,000, each file is limited to 128 MiB, the manifest to 8 MiB and the web tree to 256 MiB. The main HTML must use UTF-8. Output resource paths must fit ASCII USTAR fields.
- Inspection and conversion read the input independently. Keep the input and adapter directory unchanged between them.

For the TV runtime model, see [LG's web app types](https://webostv.developer.lge.com/develop/getting-started/web-app-types).
