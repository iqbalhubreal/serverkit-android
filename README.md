# Serverkit (Android)

Run local web servers from your phone to test web things. Pick a folder or import a ZIP, press Start, and open the page in the **in-app browser** — a tall (97%) rounded sheet that slides up from the bottom, with one tab per running server.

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
- **Upload your own project:** pick a folder or files, or **Import ZIP** (Zip Slip protected, unwraps a single top-level folder). No starter templates are included.
- Optional Wi-Fi sharing (off by default) with a QR code and a PIN for other devices.
- Foreground service keeps servers alive with the screen off (with wake and Wi-Fi locks while sharing); notification has "Stop all".
- Built-in file manager, code editor (CodeMirror: syntax colours, line numbers, find and replace, undo, symbol keys; rebuild with `tools/update_editor.sh`) and ZIP export for imported ZIPs: import images, models and videos (up to 500 MB each), make folders, rename, move, replace, preview images, save a file to the phone. Projects with a Python backend are still limited to 200 MB in total.
- Request log with error filter and details, and a Python log screen.
- In-app browser: file uploads, downloads, fullscreen video, desktop layout. Closing it keeps your tabs.
- A server that is still starting can be cancelled.
- Dotfiles (except `/.well-known/`), `serverkit.json`, and Python source/bytecode files are never served.

## What the app does not build

Files are served exactly as uploaded. There is no Node.js or npm, so a project that needs a build step (React JSX with `import`s, Vite, Next.js, Svelte, TypeScript) must be built on a computer first; upload the output folder (usually `dist/` or `build/`).

## Running Python scripts

Open **Edit files**, tap a `.py` file, then **Run**. No web server is needed. The output screen shows `print()` and errors, answers `input()`, takes command-line arguments and has a **Stop** button. A script keeps running (with a notification) after you leave the screen. One script runs at a time.

- Included packages: Flask, NumPy 1.26, Pillow 11, packaging, certifi and their dependencies. Add others with **Python packages** on the main screen.
- The installer only takes ready-made builds (pure-Python wheels, and Android wheels from PyPI or [Chaquopy's repository](https://chaquo.com/pypi-13.1/)). It compiles nothing. FastAPI needs the older line: `fastapi<0.100 pydantic<2 uvicorn`, started from a script with `uvicorn.run(app)`; the server's Python backend itself is WSGI only.
- There is no `ffmpeg` command. Use `serverkit_ffmpeg.run([...])`.
- Not available: desktop windows (tkinter, pygame) and `multiprocessing`.
- **Stop** takes effect when a long native call (a big NumPy operation, a network read) returns.
- Android may still end a long job if the phone is short of memory or restricts background apps.

## Security
- CORS is off by default, so other websites open on the phone cannot read your servers.
- Requests with an unknown `Host` name are refused (DNS rebinding), as are cross-site writes while CORS is off.
- Devices on Wi-Fi must enter the server's PIN. Ten wrong tries block that device for a minute.
- In Python mode, databases, keys, `.env`, `cookies.txt`, logs and `vendor/` are not downloadable. Add `"allowDataFiles": true` to `serverkit.json` to change this.
- Traffic is plain HTTP. Share only on networks you trust.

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
- GET, POST, PUT, PATCH, DELETE with `Content-Length` or `Transfer-Encoding: chunked` bodies up to 250 MB. Large responses are spooled to disk; there is no streaming or WebSocket support.
- Editing a file in the folder reloads the app on the next request.
- The working folder is the app's copy of your folder. With several Python servers running, the last one started sets it.
- Python needs real paths, so the folder is copied into app storage (limit 5000 files / 200 MB; `.git`, `node_modules`, `venv` skipped). A persisted sync manifest ensures files removed while Serverkit was closed are cleaned up on next start, while files your app creates or changes (SQLite databases, uploads) survive re-syncs.
- Flask is bundled. Other packages: install them from **Python packages** on the main screen, or put pure-Python ones in a `vendor/` (or `site-packages/`) folder next to `app.py`; anything with C extensions must be added to `chaquopy { pip { install(...) } }` in `app/build.gradle.kts` and the APK rebuilt. There is no `pip install` on the phone.
- Put `app.run(...)` under `if __name__ == "__main__":`; it must not run on import.

## Native FFmpeg bridge

The Android build includes the maintained FFmpegKit Android library and exposes it to Python as
`serverkit_ffmpeg.run(args)`. This lets Python web apps perform native Android FFmpeg work without
placing a Linux executable in the selected folder. The app currently includes arm64-v8a and
x86_64 binaries through the FFmpeg dependency. The dependency is the LGPL variant; codec
availability for H.264, HEVC, and AV1 encoding depends on the device's MediaCodec hardware.

## Build
`gradle assembleDebug` or `gradle bundleRelease` (Gradle 8.11.1, JDK 17, Python 3.13), or open in Android Studio.
The Gradle wrapper jar is not included; run `gradle wrapper` once to create it. Tests: `python -m unittest discover -s tests`.

Optional environment variables:
- `SERVERKIT_VERSION_NAME` overrides `versionName` (defaults to `1.0.0`).
- `SERVERKIT_KEYSTORE`, `SERVERKIT_KEYSTORE_PASSWORD`, `SERVERKIT_KEY_ALIAS`, `SERVERKIT_KEY_PASSWORD` enable release signing.

## Publishing on Google Play
- Upload the `.aab` from the CI artifact, signed with your own key.
- Declare the `specialUse` foreground service (local web server) in Play Console.
- Provide a privacy policy and fill in the Data safety form.
- Code that users load (Python, JavaScript) must not be used to break Play policies. Do not ship or advertise downloaders for sites that forbid it.
- `tools/check_16kb.py` checks native libraries for 16 KB page support (CI runs it).

## Bridge methods
`app.info`, `app.ready`, `server.add|save|remove|pickFolder|pickFiles|importZip|clearRoot|start|cancelStart|stop|clearLog`, `pip.list|install|remove`, `project.list|read|write|delete|export|folders|preview|mkdir|move|import|replace|saveFile`, `python.logs|clearLogs`, `script.start|status|input|stop`, `browser.open`, `qr.make`, `system.copy`, `system.open`. Events pushed to the UI: `request`, `status`, `error`.

## Limits
- Ports below 1024 are not possible on Android without root.
- Static serving is GET/HEAD only; other methods need Python mode. No HTTPS yet.
- Python mode needs a build machine with Python 3 for Chaquopy's pip step and supports `arm64-v8a` and `x86_64` only.
- Folder listing/live reload on very large trees is capped (3000 entries scanned, `.git`/`node_modules` skipped).
