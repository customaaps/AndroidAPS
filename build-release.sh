#!/bin/bash
# Builds the signed release APKs. The signing values are NOT in this repository:
# it is public. They come from signing.properties (git-ignored) next to this file,
# or from the environment:
#
#   STORE_FILE=/path/to/keystore.jks
#   STORE_PASSWORD=...
#   KEY_ALIAS=...
#   KEY_PASSWORD=...
#
# The keystore for this fork is the same one the other AAPS checkout uses; see
# the "Release signing" memory note.
set -e

cd "$(dirname "$0")"

PROPS="signing.properties"
if [ -f "$PROPS" ]; then
    set -a
    # shellcheck disable=SC1090
    . "$PROPS"
    set +a
fi

for name in STORE_FILE STORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do
    if [ -z "${!name}" ]; then
        echo "Missing $name: put it in $PROPS or export it." >&2
        exit 1
    fi
done

if [ -n "$(git status -s | grep -v '^??')" ]; then
    echo "The tree has uncommitted changes; the build refuses a release from it." >&2
    git status -s | grep -v '^??' >&2
    exit 1
fi

echo "Building AAPS release APKs"
echo "Branch:   $(git rev-parse --abbrev-ref HEAD) at $(git rev-parse --short HEAD)"
echo "Keystore: $STORE_FILE (alias $KEY_ALIAS)"
echo

./gradlew :app:assembleFullRelease :wear:assembleFullRelease --no-daemon \
    -Pandroid.injected.signing.store.file="$STORE_FILE" \
    -Pandroid.injected.signing.store.password="$STORE_PASSWORD" \
    -Pandroid.injected.signing.key.alias="$KEY_ALIAS" \
    -Pandroid.injected.signing.key.password="$KEY_PASSWORD"

VERSION=$(grep 'val appVersion' buildSrc/src/main/kotlin/Versions.kt | cut -d'"' -f2)
PHONE=app/build/outputs/apk/full/release/app-full-release.apk
WEAR=wear/build/outputs/apk/full/release/wear-full-release.apk

for apk in "$PHONE" "$WEAR"; do
    if [ ! -f "$apk" ]; then
        echo "APK not found: $apk" >&2
        exit 1
    fi
done

cp "$PHONE" "aaps-$VERSION.apk"
cp "$WEAR" "aaps-wear-$VERSION.apk"

echo
echo "Signed APKs for $VERSION:"
ls -lh "aaps-$VERSION.apk" "aaps-wear-$VERSION.apk"
shasum -a 256 "aaps-$VERSION.apk" "aaps-wear-$VERSION.apk"
