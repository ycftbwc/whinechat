#!/usr/bin/env bash
set -euo pipefail

# Downloads official OFL-1.1 variable TTF fonts from google/fonts into the
# Android designsystem module. Run in CI before Gradle builds (never on the
# local workstation).

FONT_DIR="${1:-app/designsystem/src/main/res/font}"
mkdir -p "$FONT_DIR"

BASE="https://raw.githubusercontent.com/google/fonts/main/ofl"

curl -fsSL --retry 3 -o "$FONT_DIR/bricolage_grotesque.ttf" \
  "$BASE/bricolagegrotesque/BricolageGrotesque%5Bopsz%2Cwdth%2Cwght%5D.ttf"
curl -fsSL --retry 3 -o "$FONT_DIR/source_sans_3.ttf" \
  "$BASE/sourcesans3/SourceSans3%5Bwght%5D.ttf"
curl -fsSL --retry 3 -o "$FONT_DIR/source_sans_3_italic.ttf" \
  "$BASE/sourcesans3/SourceSans3-Italic%5Bwght%5D.ttf"

test -s "$FONT_DIR/bricolage_grotesque.ttf"
test -s "$FONT_DIR/source_sans_3.ttf"
test -s "$FONT_DIR/source_sans_3_italic.ttf"

echo "Fetched fonts into $FONT_DIR:"
sha256sum "$FONT_DIR"/*.ttf
