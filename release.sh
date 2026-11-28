#!/bin/zsh
# Publishes a new version: bumps the version and build number, tests, builds, zips,
# writes the in-app update feed (docs/appcast.xml), commits, tags and creates a GitHub release.
#
#   ./release.sh 1.1.0
#
# Before running: commit your changes, including a "## 1.1.0" section at the top of CHANGELOG.md.
set -euo pipefail
cd "$(dirname "$0")"

VERSION=${1:?usage: ./release.sh <version, e.g. 1.1.0>}
PLIST=Resources/Info.plist
[[ $VERSION =~ '^[0-9]+\.[0-9]+\.[0-9]+$' ]] || { echo "version must look like 1.2.3" >&2; exit 1; }
[[ -z $(git status --porcelain) ]] || { echo "commit your changes first" >&2; exit 1; }
grep -q "^## $VERSION" CHANGELOG.md || { echo "add a '## $VERSION' section to CHANGELOG.md first" >&2; exit 1; }
git rev-parse -q --verify "refs/tags/v$VERSION" >/dev/null && { echo "v$VERSION already exists" >&2; exit 1; }

# Build number: one more than the last release, never reused.
BUILD=$(( $(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' $PLIST) + 1 ))
/usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString $VERSION" -c "Set :CFBundleVersion $BUILD" $PLIST

swift test
./build.sh
ZIP="build/Nextroom-$VERSION.zip"
rm -f "$ZIP"
ditto -c -k --keepParent build/Nextroom.app "$ZIP"

./appcast.sh "$VERSION" "$BUILD" "$ZIP"

git add docs/appcast.xml
git commit -q -m "Release $VERSION (build $BUILD)" -- $PLIST docs/appcast.xml
git tag -a "v$VERSION" -m "Nextroom $VERSION (build $BUILD)"
git push -q origin HEAD "v$VERSION"

# Release notes: the CHANGELOG section for this version.
NOTES=$(awk -v v="## $VERSION" 'index($0, v) == 1 {on=1; next} /^## / {on=0} on' CHANGELOG.md)
gh release create "v$VERSION" "$ZIP" --title "Nextroom $VERSION" --notes "$NOTES
---
Build $BUILD · macOS 26 or later · not notarized: see the README for how to open it the first time."
echo "Released Nextroom $VERSION (build $BUILD)"
