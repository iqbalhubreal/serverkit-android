#!/bin/sh
# Rebuilds the offline code editor, app/src/main/assets/web/js/lib/codemirror.js (needs Node.js and npm).
set -e
here=$(cd "$(dirname "$0")" && pwd)
out="$here/../app/src/main/assets/web/js/lib"
work=$(mktemp -d)
cp "$here/editor/entry.js" "$work/"
cd "$work"
npm init -y >/dev/null
npm install --no-audit --no-fund \
  @codemirror/state@6 @codemirror/view@6 @codemirror/commands@6 @codemirror/language@6 \
  @codemirror/autocomplete@6 @codemirror/search@6 @codemirror/lang-javascript@6 @codemirror/lang-html@6 \
  @codemirror/lang-css@6 @codemirror/lang-python@6 @codemirror/lang-json@6 @codemirror/lang-markdown@6 \
  @lezer/highlight@1 esbuild@0.28.2
mkdir -p "$out"
npx esbuild entry.js --bundle --minify --format=iife --legal-comments=none --outfile="$out/codemirror.js"
cp node_modules/@codemirror/view/LICENSE "$out/codemirror.LICENSE.txt"
rm -rf "$work"
