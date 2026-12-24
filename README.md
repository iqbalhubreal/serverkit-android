# Serverkit (Android)

Run local web servers from your phone to test web things. Pick a folder, import a ZIP, or create a starter template, press Start, and open the page in the **in-app browser** — a tall (97%) rounded sheet that slides up from the bottom, with one tab per running server.

The UI is a web app (`app/src/main/assets/web`); the engine is native Kotlin. The web UI talks to Kotlin through a single bridge (`ServerkitNative.call`) — the same pattern as Toolkit and Sharekit. The matching web demo lives in the `serverkit` repo.

## Features
- Any number of servers at once (8080, 9090, 3000 …), each with its own folder/files/project, name, and port (1024–65535).
- **Upgraded in-app browser (`BrowserSheet.kt`):**
  - 97%-height rounded Material 3 sheet with gesture-bar/keyboard inset handling.
  - Pill tab strip with live status dots (loaded, loading, error) and pinned close button.
  - Editable URL bar (`Go` resolves relative paths like `/api/hello` against the tab's origin).
  - **Back**, **Forward**, **Reload/Stop**, **Copy** URL, **Desktop/Mobile** user-agent toggle, and **Open ↗** externally.
  - Collapsible per-tab **JS Console drawer** (`All` / `Errors` / `Warn` filters, error badge, timestamps, `file:line`, and `Clear`).
- **Static & modern web:** Range requests, `index.html`, folder listings, CORS, SPA fallback, live reload, and **Cross-Origin Isolation (COOP/COEP)** toggle for `SharedArrayBuffer` and multi-threaded WebAssembly. `.wasm`, `.mjs`, `.webmanifest`, `.map`, and modern image/font MIME types are mapped out of the box.
- **Per-folder `serverkit.json`:** Optional config file inside any served folder for custom `headers`, `redirects` (`301`/`302`/`307`/`308`), extra `mimeTypes`, and overrides for `cors`, `spa`, and `coi`.
- **ZIP import & starter templates:**
  - **Import ZIP** safely extracts `.zip` archives into app storage (Zip Slip protected, unwraps single top-level wrapper folders).
  - One-tap **Starter templates** for **HTML**, **WASM** (`add.wasm` with `coi: true`), and **Flask** API.
- **Config export / import:** Back up and restore your server list as JSON via the clipboard.
- Optional Wi-Fi sharing (off by default) with a QR code.
- Foreground service keeps servers alive with the screen off; notification has "Stop all".
- A server that is still starting can be cancelled from its card before the port is bound.
- Dotfiles (except `/.well-known/`), `serverkit.json`, and Python source/bytecode files are blocked from static serving and hidden from directory listings.

### Example `serverkit.json`

```json
{
  "coi": true,
  "spa": true,
  "headers": { "X-Demo": "1" },
  "mimeTypes": { "wgsl": "text/wgsl" },
  "redirects": {
    "/old": "/new",
    "/docs": { "to": "/docs/index.html", "status": 301 }
  }
}
```

## Python backend (Flask / WSGI)
Turn on **Python backend** in a server's options. Serverkit runs `app.py` (or `main.py`, `server.py`, `wsgi.py`) from the folder, in-process, through [Chaquopy](https://chaquo.com/chaquopy/). The app must expose a WSGI callable named `app` (or `application`, or a `create_app()` function):

```python
from flask import Flask, jsonify
app = Flask(__name__)

@app.get("/api/hello")
def hello(): return jsonify(msg="hi")
```

- The app answers first. If it returns 404 for a GET and a matching file exists in the folder, that file is served instead, so `index.html` and your API live on one origin (no CORS needed). `.py`, `.pyc`, `.pyo`, and `__pycache__/` are never served.
- GET, POST, PUT, PATCH, DELETE with `Content-Length` or `Transfer-Encoding: chunked` bodies up to 20 MB. Responses are buffered (no streaming or websockets).
- Editing a file in the folder reloads the app on the next request.
- Python needs real paths, so the folder is copied into app storage (limit 5000 files / 200 MB; `.git`, `node_modules`, `venv` skipped). A persisted sync manifest ensures files removed while Serverkit was closed are cleaned up on next start, while files your app creates (SQLite databases, uploads) survive re-syncs.
- Flask is bundled. Other packages: pure-Python ones can go in a `vendor/` (or `site-packages/`) folder next to `app.py`; anything with C extensions must be added to `chaquopy { pip { install(...) } }` in `app/build.gradle.kts` and the APK rebuilt. There is no `pip install` on the phone.
- Put `app.run(...)` under `if __name__ == "__main__":`; it must not run on import.
- Try it with `examples/flask-demo` or the built-in **Flask** starter template.

## JavaScript runtime (QuickJS) for yt-dlp

Python apps that use yt-dlp need a JavaScript runtime to solve YouTube's signature challenges. Android only runs executables from an app's native library directory, so Serverkit ships [QuickJS-ng](https://github.com/quickjs-ng/quickjs) (MIT licence) as `libqjs.so` in `jniLibs`:

- `scripts/build-qjs.sh` cross-compiles it with the Android NDK for arm64-v8a and x86_64 (16 KB page aligned). CI runs it before the Gradle build; locally run `bash scripts/build-qjs.sh` once (needs the NDK, cmake and git).
- `packaging { jniLibs { useLegacyPackaging = true } }` makes Android extract it so it can be executed.
- Python code finds it through the `SERVERKIT_NATIVE_LIB_DIR` environment variable (set in `PythonBackend`) or `Python.getPlatform().getApplication()`, and passes `{"quickjs": {"path": ...}}` to yt-dlp's `js_runtimes` option.
- The clipper's `/health` page runs a self-test (`libqjs.so -e "console.log(6*7)"`) so you can see whether the phone lets it run.

## Native FFmpeg bridge

The Android build includes the maintained FFmpegKit Android library and exposes it to Python as
`serverkit_ffmpeg.run(args)`. This lets Python web apps perform native Android FFmpeg work without
placing a Linux executable in the selected folder. The app currently includes arm64-v8a and
x86_64 binaries through the FFmpeg dependency. The dependency is the LGPL variant; codec
availability for H.264, HEVC, and AV1 encoding depends on the device's MediaCodec hardware.

## Build
Open in Android Studio, or: `gradle assembleDebug` (Gradle 8.9, JDK 17). The Gradle wrapper jar is not included; run `gradle wrapper` once to create it.

APKs are split by ABI (`arm64-v8a` and `x86_64`) via `splits.abi` in `app/build.gradle.kts` so devices only download the native runtime they need.

Optional environment variables:
- `SERVERKIT_VERSION_NAME` — overrides `versionName` (defaults to `1.0.0`).
- `SERVERKIT_KEYSTORE`, `SERVERKIT_KEYSTORE_PASSWORD`, `SERVERKIT_KEY_ALIAS`, `SERVERKIT_KEY_PASSWORD` — enables release signing.

## Bridge methods
`app.info`, `app.ready`, `server.add|save|remove|pickFolder|pickFiles|importZip|createTemplate|clearRoot|start|cancelStart|stop`, `config.export|import`, `browser.open`, `qr.make`, `system.copy`, `system.open`. Events pushed to the UI: `request`, `status`, `error`.

## Limits
- Ports below 1024 are not possible on Android without root.
- Static serving is GET/HEAD only; other methods need Python mode. No HTTPS yet.
- Python mode needs a build machine with Python 3 for Chaquopy's pip step and supports `arm64-v8a` and `x86_64` only.
- Servers are plain HTTP; only turn on Wi-Fi sharing on networks you trust.
- Folder listing/live reload on very large trees is capped (3000 entries scanned, `.git`/`node_modules` skipped).
