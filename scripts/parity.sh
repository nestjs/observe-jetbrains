#!/bin/sh
# Rewrites the parity fixture from ../observe-vscode, where its tools are installed too.
set -e
cd "$(dirname "$0")/.."
out=$(mktemp -d)
../observe-vscode/node_modules/.bin/esbuild scripts/parity.ts --bundle --platform=node --format=cjs \
  --alias:typescript="$PWD/../observe-vscode/node_modules/typescript" --outfile="$out/parity.cjs" --log-level=warning
node "$out/parity.cjs" src/test/resources/parity.json
rm -r "$out"
