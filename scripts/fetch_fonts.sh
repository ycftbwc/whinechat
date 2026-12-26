#!/usr/bin/env bash
set -euo pipefail

# Downloads static OFL-1.1 TTF font weights from Fontsource CDN into the Android
# designsystem module so Robolectric and Android API 26+ render crisp weights
# without variable-axis fallback to Ultra-Light.

FONT_DIR="${1:-app/designsystem/src/main/res/font}"
mkdir -p "$FONT_DIR"
rm -f "$FONT_DIR"/*.ttf

BASE="https://cdn.jsdelivr.net/fontsource/fonts"

curl -fsSL --retry 3 -o "$FONT_DIR/bricolage_grotesque_semibold.ttf" \
  "$BASE/bricolage-grotesque@latest/latin-600-normal.ttf"
curl -fsSL --retry 3 -o "$FONT_DIR/bricolage_grotesque_bold.ttf" \
  "$BASE/bricolage-grotesque@latest/latin-700-normal.ttf"
curl -fsSL --retry 3 -o "$FONT_DIR/source_sans_3_regular.ttf" \
  "$BASE/source-sans-3@latest/latin-400-normal.ttf"
curl -fsSL --retry 3 -o "$FONT_DIR/source_sans_3_semibold.ttf" \
  "$BASE/source-sans-3@latest/latin-600-normal.ttf"
curl -fsSL --retry 3 -o "$FONT_DIR/source_sans_3_italic.ttf" \
  "$BASE/source-sans-3@latest/latin-400-italic.ttf"

for f in bricolage_grotesque_semibold bricolage_grotesque_bold source_sans_3_regular source_sans_3_semibold source_sans_3_italic; do
  test -s "$FONT_DIR/${f}.ttf"
done

echo "Fetched static OFL fonts into $FONT_DIR:"
sha256sum "$FONT_DIR"/*.ttf
