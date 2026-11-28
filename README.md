# Serverkit (Android)

Run local web servers from your phone to test web things. Pick a folder or some files, press Start, and open the page in the **in-app browser** — a big sheet that slides up from the bottom, with one tab per running server.

The UI is a web app (`app/src/main/assets/web`); the engine is native Kotlin. The web UI talks to Kotlin through a single bridge (`ServerkitNative.call`) — the same pattern as Toolkit and Sharekit. The matching web demo lives in the `serverkit` repo.

## Features
- Any number of servers at once (8080, 9090, 3000 …), each with its own folder/files, name and port (1024–65535).
- In-app browser sheet with a tab per running server; switch freely, back/reload/open in Chrome.
- Static files: Range requests, `index.html`, folder listing, CORS, SPA fallback, live reload.
- Optional Wi-Fi sharing (off by default) with a QR code.
- Foreground service keeps servers alive with the screen off; notification has "Stop all".

## Build
Open in Android Studio, or: `gradle assembleDebug` (Gradle 8.9, JDK 17). The Gradle wrapper jar is not included; run `gradle wrapper` once to create it.

Release signing is optional via env vars `SERVERKIT_KEYSTORE`, `SERVERKIT_KEYSTORE_PASSWORD`, `SERVERKIT_KEY_ALIAS`, `SERVERKIT_KEY_PASSWORD`.

## Bridge methods
`app.info`, `app.ready`, `server.add|save|remove|pickFolder|pickFiles|clearRoot|start|stop`, `browser.open`, `qr.make`, `system.copy`, `system.open`. Events pushed to the UI: `request`, `status`, `error`.

## Limits
- Ports below 1024 are not possible on Android without root.
- v1 serves static files only (no uploads, no HTTPS yet).
- Servers are plain HTTP; only turn on Wi-Fi sharing on networks you trust.
- Folder listing/live reload on very large trees is capped (3000 entries scanned, `.git`/`node_modules` skipped).
