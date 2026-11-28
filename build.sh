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
# macOS 26 notifications take the icon from a compiled asset catalog (CFBundleIconName), not the .icns.
ICONS=$(mktemp -d)
mkdir -p "$ICONS/Assets.xcassets/AppIcon.appiconset"
iconutil -c iconset Resources/AppIcon.icns -o "$ICONS/AppIcon.iconset"
cp "$ICONS"/AppIcon.iconset/*.png "$ICONS/Assets.xcassets/AppIcon.appiconset/"
{
  echo '{"images":['
  sep=""
  for s in 16 32 128 256 512; do for k in 1 2; do
    if [[ $k == 2 ]]; then f="icon_${s}x${s}@2x.png"; else f="icon_${s}x${s}.png"; fi
    printf '%s{"idiom":"mac","size":"%sx%s","scale":"%sx","filename":"%s"}' "$sep" $s $s $k "$f"; sep=","
  done; done
  echo '],"info":{"version":1,"author":"xcode"}}'
} > "$ICONS/Assets.xcassets/AppIcon.appiconset/Contents.json"
xcrun actool "$ICONS/Assets.xcassets" --compile "$APP/Contents/Resources" --platform macosx \
  --minimum-deployment-target 26.0 --app-icon AppIcon --output-partial-info-plist "$ICONS/partial.plist" >/dev/null
rm -rf "$ICONS"
# A stable local identity keeps Keychain access across rebuilds; falls back to ad-hoc without it.
SIGN_ID="-"
security find-identity -p codesigning | grep -q '"Nextroom Dev"' && SIGN_ID="Nextroom Dev"
# Sparkle (in-app updates): embed the framework and sign its helpers inside out, before the app.
mkdir -p "$APP/Contents/Frameworks"
ditto .build/artifacts/sparkle/Sparkle/Sparkle.xcframework/macos-arm64_x86_64/Sparkle.framework "$APP/Contents/Frameworks/Sparkle.framework"
SPK="$APP/Contents/Frameworks/Sparkle.framework/Versions/B"
codesign --force --sign "$SIGN_ID" "$SPK/XPCServices/Installer.xpc"
codesign --force --sign "$SIGN_ID" --preserve-metadata=entitlements "$SPK/XPCServices/Downloader.xpc"
codesign --force --sign "$SIGN_ID" "$SPK/Autoupdate" "$SPK/Updater.app"
codesign --force --sign "$SIGN_ID" "$APP/Contents/Frameworks/Sparkle.framework"
# WebRTC (voice, page 14).
ditto .build/artifacts/webrtc-xcframework/LiveKitWebRTC/LiveKitWebRTC.xcframework/macos-arm64_x86_64/LiveKitWebRTC.framework "$APP/Contents/Frameworks/LiveKitWebRTC.framework"
codesign --force --sign "$SIGN_ID" "$APP/Contents/Frameworks/LiveKitWebRTC.framework"
codesign --force --sign "$SIGN_ID" --entitlements Resources/Nextroom.entitlements "$APP"
echo "Built $APP"
