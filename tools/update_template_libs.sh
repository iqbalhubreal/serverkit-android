#!/usr/bin/env bash
# Rebuilds the offline libraries that the app's starter templates ship with.
# Needs node/npm. The output is committed, so CI does not run this.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/assets/templates/lib"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK"
npm init -y >/dev/null
npm install --ignore-scripts --no-audit --no-fund \
  react@19.3.1 react-dom@19.3.1 @babel/standalone@8.1.9 vue@3.5.48 htmx.org@2.0.11 \
  @tailwindcss/browser@4.3.5 @sqlite.org/sqlite-wasm@3.55.0-build1 esbuild@0.28.2
node node_modules/esbuild/install.js
mkdir -p "$OUT"
# React 19 no longer ships a <script> build, so bundle one that sets window.React / window.ReactDOM.
cat > react-entry.js <<'JS'
import * as React from 'react';
import { createRoot } from 'react-dom/client';
window.React = React;
window.ReactDOM = { createRoot };
JS
node_modules/.bin/esbuild react-entry.js --bundle --minify --format=iife --legal-comments=eof \
  '--define:process.env.NODE_ENV="production"' --outfile="$OUT/react.js"
cp node_modules/@babel/standalone/babel.min.js "$OUT/babel.js"
cp node_modules/vue/dist/vue.global.prod.js "$OUT/vue.js"
cp node_modules/htmx.org/dist/htmx.min.js "$OUT/htmx.js"
cp node_modules/@tailwindcss/browser/dist/index.global.js "$OUT/tailwind.js"
D=node_modules/@sqlite.org/sqlite-wasm
node_modules/.bin/esbuild $D/dist/index.mjs --bundle --minify --format=esm --outfile="$OUT/sqlite3.mjs"
cp $D/dist/sqlite3.wasm "$OUT/sqlite3.wasm"
# Licences travel with the files they cover.
cat node_modules/react/LICENSE > "$OUT/react.LICENSE.txt"
cp node_modules/@babel/standalone/LICENSE "$OUT/babel.LICENSE.txt" 2>/dev/null || cp node_modules/@babel/core/LICENSE "$OUT/babel.LICENSE.txt"
cp node_modules/vue/LICENSE "$OUT/vue.LICENSE.txt"
cp node_modules/htmx.org/LICENSE "$OUT/htmx.LICENSE.txt"
cp node_modules/@tailwindcss/browser/LICENSE "$OUT/tailwind.LICENSE.txt"
cp $D/dist/LICENSE.md "$OUT/sqlite3.LICENSE.txt"
