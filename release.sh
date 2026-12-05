#!/bin/zsh
# Publishes a new version: bumps the version and build number, tests, builds, zips,
# writes the in-app update feed (docs/appcast.xml), builds the signed Android APK with the same version,
# commits, tags and creates a GitHub release with both.
#
#   ./release.sh 1.1.0
#
# Before running: commit your changes, including a "## 1.1.0" section at the top of CHANGELOG.md.
# The Android key is ~/.nextroom-keys/android-release.jks; its password is in the Keychain (nextroom-android-keystore).
set -euo pipefail
cd "$(dirname "$0")"

VERSION=${1:?usage: ./release.sh <version, e.g. 1.1.0>}
PLIST=Resources/Info.plist
[[ $VERSION =~ '^[0-9]+\.[0-9]+\.[0-9]+$' ]] || { echo "version must look like 1.2.3" >&2; exit 1; }
[[ -z $(git status --porcelain) ]] || { echo "commit your changes first" >&2; exit 1; }
grep -q "^## $VERSION" CHANGELOG.md || { echo "add a '## $VERSION' section to CHANGELOG.md first" >&2; exit 1; }
git rev-parse -q --verify "refs/tags/v$VERSION" >/dev/null && { echo "v$VERSION already exists" >&2; exit 1; }
NEXTROOM_KEYSTORE_PASSWORD=$(security find-generic-password -s nextroom-android-keystore -w) \
    || { echo "Android keystore password not in the Keychain" >&2; exit 1; }
export NEXTROOM_KEYSTORE_PASSWORD

# Build number: one more than the last release, never reused.
BUILD=$(( $(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' $PLIST) + 1 ))
/usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString $VERSION" -c "Set :CFBundleVersion $BUILD" $PLIST

swift test
./build.sh
ZIP="build/Nextroom-$VERSION.zip"
rm -f "$ZIP"
ditto -c -k --keepParent build/Nextroom.app "$ZIP"

./appcast.sh "$VERSION" "$BUILD" "$ZIP"

# Android: the build number is its versionCode, so it only ever goes up too.
APK="build/Nextroom-$VERSION.apk"
(cd android && JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@21} ./gradlew -q testDebugUnitTest assembleRelease \
    -PversionName="$VERSION" -PversionCode="$BUILD")
cp android/build/outputs/apk/release/Nextroom-release.apk "$APK"

git add docs/appcast.xml
git commit -q -m "Release $VERSION (build $BUILD)" -- $PLIST docs/appcast.xml
git tag -a "v$VERSION" -m "Nextroom $VERSION (build $BUILD)"
git push -q origin HEAD "v$VERSION"

# Release notes: the CHANGELOG section for this version.
NOTES=$(awk -v v="## $VERSION" 'index($0, v) == 1 {on=1; next} /^## / {on=0} on' CHANGELOG.md)
gh release create "v$VERSION" "$ZIP" "$APK" --title "Nextroom $VERSION" --notes "$NOTES
---
Build $BUILD · Mac: macOS 26 or later, not notarized: see the README for how to open it the first time.
Android: Android 10 or later on a 64-bit ARM phone. Install the APK once; after that the app offers updates itself."
echo "Released Nextroom $VERSION (build $BUILD)"
