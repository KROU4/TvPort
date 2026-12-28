# Compatibility guide

An APK can contain an entire web app, a few support pages, or only an Android UI. Inspection searches for usable assets and identifies common blockers. It cannot prove that a page is the intended interface or that every feature works on a specific TV.

## Identify the application type

```mermaid
flowchart LR
    Inspect[Inspect APK] --> Mode{Mode}
    Mode -->|Native| Runtime[Check Activity and media support]
    Mode -->|Hosted| Network[Review HTTPS destination]
    Runtime --> Test
    Network --> Test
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

With no options, TvPort checks for an explicitly configured hosted client, then an embedded web entry point, then the Android launcher. Explicit `--adapter` and `--web-root` options select a web source directly.

### Android activities

`Native` means that TvPort found an Android launcher and translated its supported code. The resulting webOS app runs a compact instruction interpreter in JavaScript. The converter reads the archive locally without launching the APK on your computer. The IPK contains the translated program, resources and runtime. It requires no separate player or per-app frontend.

| Area | Supported subset |
| --- | --- |
| Startup | A single Activity with a MAIN launcher, including TV launchers, plus basic create, start, resume and pause callbacks |
| Program | DEX method calls across files, selected class initializers, fields, integer and float operations, arrays, branches and switches |
| Interface | Programmatic views and selected binary or text XML layouts, including TextView, EditText, Button, LinearLayout, FrameLayout and basic RelativeLayout |
| Input | Focus movement, Enter, click listeners, public XML click handlers and selected gestures |
| State | Selected SharedPreferences calls stored in the TV browser's local storage |
| Video | VideoView and MediaController with supported packaged raw resources or HTTPS media. Press Enter if autoplay is blocked. |

The compiler follows calls from the launcher and callbacks. An unsupported instruction, framework call or layout can stop conversion. Inspection cannot establish which branch will run for every input. Some apps may start with missing menus, settings or secondary screens. Layout rules, fonts, gestures, hardware brightness and power behavior can differ from Android. Test the specific features you need.

TvPort does not provide ART, the Android system, a general JNI runtime, Compose, ExoPlayer or background services. It cannot provide missing codecs, DRM licenses or remote backends. The translation limits include 32 DEX files totaling 128 MiB, 2,048 reachable methods and 128 layout files totaling 4 MiB. Runtime instruction and recursion budgets stop excessively long calls.

For the input formats, see the Android references for [DEX](https://source.android.com/docs/core/runtime/dex-format) and [Dalvik instructions](https://source.android.com/docs/core/runtime/dalvik-bytecode).

### Hosted clients

`Hosted` uses the explicit [Capacitor server URL](https://capacitorjs.com/docs/config) in a recognized APK configuration. The IPK opens the configured HTTPS client. It depends on that site and does not include Android plugins. The site can change after packaging or redirect to another origin. Check the host reported by `inspect` before launching it. This mode does not estimate native compatibility.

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
| No matching entry point | Check the launcher, DEX files and alternate web roots. |
| Android or plugin bridge | Replace required Android calls with web equivalents. A narrow guarded clipboard pattern with a browser fallback is accepted. |
| Local `/api/` request | Use a web-accessible backend that accepts requests from the deployed app. |
| Missing local script | Include the referenced file and check case, relative paths and the first HTML base URL. |
| Invalid archive or unsafe path | Supply a single, intact APK. Avoid links, duplicate paths and ambiguous names. |
| Package created but content fails to load | Check dynamic imports, browser support, network permissions, authentication, cookies and the TV's developer console. |
| Video playback fails | Verify the media container, codecs, delivery protocol and rights-management requirements on the actual device. |

Static checks use recognizable patterns. Dynamic code can escape detection and unused resources can trigger a refusal. TvPort does not execute the APK during conversion, remove DRM, run a local backend or validate the Android publisher's signature.

## Package details

- The manifest can be Android binary XML or ordinary XML. Unresolved label references fall back to the package name.
- The webOS ID combines a normalized Android package name with a short SHA-256 suffix. Versions of the same Android package share an ID across modes.
- The IPK version uses up to three leading numeric components, filling missing components with zero. A version without a numeric prefix maps to `1.0.0`.
- TvPort generates `appinfo.json` and `packageinfo.json`. Use valid 80 × 80 and 130 × 130 PNGs named `icon.png` and `largeIcon.png` to provide your own icons. The packager can generate fallback icons.
- The input limit is 512 MiB for both the APK file and the sum of expanded entries. The entry limit is 50,000, each file is limited to 128 MiB, the manifest to 8 MiB and the web tree to 256 MiB. The main HTML must use UTF-8. Output resource paths must fit ASCII USTAR fields.
- Inspection and conversion read the input independently. Keep the input and adapter directory unchanged between them.

For the TV runtime model, see [LG's web app types](https://webostv.developer.lge.com/develop/getting-started/web-app-types).
