#!/bin/zsh
# Writes the Sparkle update feed for one release (the app only needs the newest).
#   ./appcast.sh <version> <build> <zip> [download-url] [out-file]
# Signs the zip with the EdDSA key in this Mac's Keychain (made once with Sparkle's generate_keys).
set -euo pipefail
cd "$(dirname "$0")"
VERSION=$1 BUILD=$2 ZIP=$3
URL=${4:-https://github.com/thesouthwindin/nextroom/releases/download/v$VERSION/$(basename "$ZIP")}
OUT=${5:-docs/appcast.xml}
SIGNATURE=$(.build/artifacts/sparkle/Sparkle/bin/sign_update "$ZIP") # sparkle:edSignature="…" length="…"
# Release notes: this version's CHANGELOG section as simple HTML.
NOTES=$(awk -v v="## $VERSION" '
  index($0, v) == 1 { on = 1; next }
  /^## / { on = 0 }
  !on { next }
  { gsub(/&/, "\\&amp;"); gsub(/</, "\\&lt;"); gsub(/>/, "\\&gt;") }
  /^- / { if (li) print "</li>"; if (!ul) { print "<ul>"; ul = 1 } printf "<li>%s", substr($0, 3); li = 1; next }
  /^  / && li { printf " %s", substr($0, 3); next }
  /^$/ { next }
  { if (li) { print "</li>"; li = 0 } if (ul) { print "</ul>"; ul = 0 } print "<p>" $0 "</p>" }
  END { if (li) print "</li>"; if (ul) print "</ul>" }' CHANGELOG.md)
cat > "$OUT" <<XML
<?xml version="1.0" encoding="utf-8"?>
<rss version="2.0" xmlns:sparkle="http://www.andymatuschak.org/xml-namespaces/sparkle">
  <channel>
    <title>Nextroom</title>
    <item>
      <title>Nextroom $VERSION</title>
      <pubDate>$(LC_ALL=C date -u "+%a, %d %b %Y %H:%M:%S +0000")</pubDate>
      <sparkle:version>$BUILD</sparkle:version>
      <sparkle:shortVersionString>$VERSION</sparkle:shortVersionString>
      <sparkle:minimumSystemVersion>26.0</sparkle:minimumSystemVersion>
      <description><![CDATA[$NOTES]]></description>
      <enclosure url="$URL" $SIGNATURE type="application/octet-stream"/>
    </item>
  </channel>
</rss>
XML
echo "Wrote $OUT"
