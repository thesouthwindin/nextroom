#!/bin/zsh
# Builds build/Nextroom.app (ad-hoc signed, sandboxed).
# Second test instance on the same Mac: open -n build/Nextroom.app --args --instance B
set -euo pipefail
cd "$(dirname "$0")"
swift build -c release
APP=build/Nextroom.app
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp .build/release/Nextroom "$APP/Contents/MacOS/"
cp Resources/Info.plist "$APP/Contents/"
cp Resources/Sounds/*.wav Resources/AppIcon.icns Resources/MenuBarIcon.png "$APP/Contents/Resources/"
# A stable local identity keeps Keychain access across rebuilds; falls back to ad-hoc without it.
SIGN_ID="-"
security find-identity -p codesigning | grep -q '"Nextroom Dev"' && SIGN_ID="Nextroom Dev"
codesign --force --sign "$SIGN_ID" --entitlements Resources/Nextroom.entitlements "$APP"
echo "Built $APP"
