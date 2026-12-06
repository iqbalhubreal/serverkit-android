# Serverkit (Android)

Run local web servers from your phone to test web things. Pick a folder or some files, press Start, and open the page in the **in-app browser** — a big sheet that slides up from the bottom, with one tab per running server.

The UI is a web app (`app/src/main/assets/web`); the engine is native Kotlin. The web UI talks to Kotlin through a single bridge (`ServerkitNative.call`) — the same pattern as Toolkit and Sharekit. The matching web demo lives in the `serverkit` repo.

## Features
- Any number of servers at once (8080, 9090, 3000 …), each with its own folder/files, name and port (1024–65535).
- In-app browser sheet with a tab per running server; switch freely, back/reload/open in Chrome.
- Static files: Range requests, `index.html`, folder listing, CORS, SPA fallback, live reload.
- Optional Wi-Fi sharing (off by default) with a QR code.
- Foreground service keeps servers alive with the screen off; notification has "Stop all".
- A server which is still starting can be cancelled from its card before the port is bound.

## Python backend (Flask / WSGI)
Turn on **Python backend** in a server's options. Serverkit runs `app.py` (or `main.py`, `server.py`, `wsgi.py`) from the folder, in-process, through [Chaquopy](https://chaquo.com/chaquopy/). The app must expose a WSGI callable named `app` (or `application`, or a `create_app()` function):

```python
from flask import Flask, jsonify
app = Flask(__name__)

@app.get("/api/hello")
def hello(): return jsonify(msg="hi")
```

- The app answers first. If it returns 404 for a GET and a matching file exists in the folder, that file is served instead, so `index.html` and your API live on one origin (no CORS needed). `.py` files are never served.
- GET, POST, PUT, PATCH, DELETE with bodies up to 20 MB. Responses are buffered (no streaming or websockets).
- Editing a file in the folder reloads the app on the next request.
- Python needs real paths, so the folder is copied into app storage (limit 5000 files / 200 MB; `.git`, `node_modules`, `venv` skipped). Files your app creates there (a SQLite database, uploads) survive re-syncs and are not written back to your folder.
- Flask is bundled. Other packages: pure-Python ones can go in a `vendor/` (or `site-packages/`) folder next to `app.py`; anything with C extensions must be added to `chaquopy { pip { install(...) } }` in `app/build.gradle.kts` and the APK rebuilt. There is no `pip install` on the phone.
- Put `app.run(...)` under `if __name__ == "__main__":`; it must not run on import.
- Try it with `examples/flask-demo`.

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

Release signing is optional via env vars `SERVERKIT_KEYSTORE`, `SERVERKIT_KEYSTORE_PASSWORD`, `SERVERKIT_KEY_ALIAS`, `SERVERKIT_KEY_PASSWORD`.

## Bridge methods
`app.info`, `app.ready`, `server.add|save|remove|pickFolder|pickFiles|clearRoot|start|stop`, `browser.open`, `qr.make`, `system.copy`, `system.open`. Events pushed to the UI: `request`, `status`, `error`.

## Limits
- Ports below 1024 are not possible on Android without root.
- Static serving is GET/HEAD only; other methods need Python mode. No HTTPS yet.
- Python mode adds roughly 10-15 MB per ABI (arm64-v8a and x86_64 only) and needs a build machine with Python 3 for Chaquopy's pip step.
- Servers are plain HTTP; only turn on Wi-Fi sharing on networks you trust.
- Folder listing/live reload on very large trees is capped (3000 entries scanned, `.git`/`node_modules` skipped).
