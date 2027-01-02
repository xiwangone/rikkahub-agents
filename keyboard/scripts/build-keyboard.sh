#!/usr/bin/env bash
# Build the Yao Keyboard companion APK.
#
# Clones FlorisBoard at the pinned commit, applies keyboard/patches/*.patch
# in order, generates Traditional Chinese strings, fills the missing
# Korean/Arabic/Japanese strings, applies the keyboard name to the resulting
# translations, then builds with Gradle.
# The keyboard source tree is never committed to this repository.
#
# Usage:
#   keyboard/scripts/build-keyboard.sh [debug|release]
#
# Environment:
#   KEYBOARD_WORK_DIR   where to clone/build (default: mktemp directory,
#                       kept after the build and printed at the end)
#   KEYBOARD_SRC_DIR    reuse an existing FlorisBoard checkout instead of
#                       cloning (must be clean; patches are applied to it)
#   KEYBOARD_VERSION_NAME
#                       release tag the APK reports as its versionName
#                       (for example 3.0.13). Required for release builds
#                       so the installed keyboard compares equal to the
#                       release it shipped with instead of reporting the
#                       pinned FlorisBoard version and always looking
#                       outdated. Debug builds default to 0.0.0 and gain
#                       the usual -debug+<hash> suffix, which stays
#                       parseable as a version.
#   KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD
#                       release signing, same names as the main app release
#                       workflow. Required for release; a release build
#                       without them fails explicitly. Debug builds without
#                       them use the default debug key.
set -euo pipefail

BUILD_TYPE="${1:-debug}"
case "$BUILD_TYPE" in
  debug|release) ;;
  *) echo "::error::usage: build-keyboard.sh [debug|release]" >&2; exit 2 ;;
esac

FLORISBOARD_REPO="https://github.com/florisboard/florisboard.git"
FLORISBOARD_PIN="859b00ce3c904d5a28690bb7e9da6f2f666ece96"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
KEYBOARD_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

if [ -n "${KEYBOARD_SRC_DIR:-}" ]; then
  SRC="$KEYBOARD_SRC_DIR"
  echo "Reusing FlorisBoard checkout: $SRC"
else
  WORK="${KEYBOARD_WORK_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/yao-keyboard.XXXXXX")}"
  mkdir -p "$WORK"
  SRC="$WORK/florisboard"
  if [ ! -d "$SRC/.git" ]; then
    echo "Cloning FlorisBoard (pinned $FLORISBOARD_PIN) into $SRC"
    git clone --quiet --filter=blob:none "$FLORISBOARD_REPO" "$SRC"
  fi
  git -C "$SRC" checkout --quiet "$FLORISBOARD_PIN"
fi

HEAD="$(git -C "$SRC" rev-parse HEAD)"
if [ "$HEAD" != "$FLORISBOARD_PIN" ]; then
  echo "::error::FlorisBoard checkout is at $HEAD, expected pinned $FLORISBOARD_PIN" >&2
  echo "Update FLORISBOARD_PIN and re-verify the patch set before building." >&2
  exit 1
fi
if [ -n "$(git -C "$SRC" status --porcelain)" ]; then
  echo "::error::FlorisBoard checkout is dirty; refusing to apply patches" >&2
  git -C "$SRC" status --short >&2
  exit 1
fi

echo "Applying patch set:"
for patch in "$KEYBOARD_DIR"/patches/*.patch; do
  echo "  $(basename "$patch")"
  git -C "$SRC" apply "$patch"
done

python3 "$SCRIPT_DIR/gen-zh-hant.py" "$SRC"
python3 "$SCRIPT_DIR/gen-locale-fill.py" "$SRC"
python3 "$SCRIPT_DIR/apply-keyboard-identity.py" "$SRC"

# Version identity: the companion app compares the installed keyboard's
# versionName against the release tag, so a release APK must report the
# tag exactly, not the pinned FlorisBoard version. The clone's
# gradle.properties is disposable build input, so rewrite the version
# there. Debug keeps a parseable 0.0.0 base plus the build type's
# -debug+<hash> suffix.
VERSION_NAME="${KEYBOARD_VERSION_NAME:-}"
if [ "$BUILD_TYPE" = "release" ]; then
  if [ -z "$VERSION_NAME" ]; then
    echo "::error::release build needs KEYBOARD_VERSION_NAME set to the release tag (for example 3.0.13)" >&2
    echo "Without it the APK would report the pinned FlorisBoard version" >&2
    echo "and always look outdated next to the release it ships with." >&2
    exit 1
  fi
  if ! printf '%s' "$VERSION_NAME" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z]+)*$'; then
    echo "::error::KEYBOARD_VERSION_NAME must be an x.y.z version, was: $VERSION_NAME" >&2
    exit 1
  fi
else
  VERSION_NAME="${VERSION_NAME:-0.0.0}"
fi
if grep -q '^projectVersionName=' "$SRC/gradle.properties"; then
  sed -i "s/^projectVersionName=.*/projectVersionName=$VERSION_NAME/" "$SRC/gradle.properties"
else
  echo "projectVersionName=$VERSION_NAME" >> "$SRC/gradle.properties"
fi
echo "Keyboard versionName base: $VERSION_NAME ($BUILD_TYPE)"

# Signing: same secret names as .github/workflows/02-release.yml so the
# existing repository secrets are reused as-is. Values go only into the
# clone's local.properties (git-ignored there) and are never printed.
if [ "$BUILD_TYPE" = "release" ]; then
  missing=""
  for name in KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do
    if [ -z "${!name:-}" ]; then missing="$missing $name"; fi
  done
  if [ -n "$missing" ]; then
    echo "::error::release build needs signing secrets, missing:$missing" >&2
    echo "Set them as repository secrets (same names as the main app" >&2
    echo "release workflow) or build debug instead. Not producing an" >&2
    echo "unsigned or debug-signed release APK." >&2
    exit 1
  fi
fi
if [ -n "${KEYSTORE_BASE64:-}" ]; then
  KEYSTORE="$SRC/keyboard-release.jks"
  printf '%s' "$KEYSTORE_BASE64" | base64 -d > "$KEYSTORE"
  {
    echo "storeFile=$KEYSTORE"
    echo "storePassword=${KEYSTORE_PASSWORD:-}"
    echo "keyAlias=${KEY_ALIAS:-}"
    echo "keyPassword=${KEY_PASSWORD:-}"
  } >> "$SRC/local.properties"
  echo "Signing credentials written to clone local.properties"
else
  echo "No KEYSTORE_BASE64: debug key will be used"
fi

cd "$SRC"
chmod +x gradlew
case "$BUILD_TYPE" in
  debug)   TASK=":app:assembleDebug" ;;
  release) TASK=":app:assembleRelease" ;;
esac
echo "Building $TASK"
./gradlew "$TASK" --no-daemon --stacktrace

echo "APK output:"
find app/build/outputs/apk -name '*.apk' -exec ls -l {} \;

# Signing scheme check, same as the companion app: V2, V3 and V4 must all be
# present. Fail the build instead of shipping an APK that silently lost a
# scheme to an AGP default change.
APKSIGNER=""
for candidate in \
  "${ANDROID_HOME:-}"/build-tools/*/apksigner \
  "${ANDROID_SDK_ROOT:-}"/build-tools/*/apksigner; do
  if [ -x "$candidate" ]; then APKSIGNER="$candidate"; fi
done
if [ -z "$APKSIGNER" ]; then
  echo "::error::apksigner not found under ANDROID_HOME/ANDROID_SDK_ROOT build-tools" >&2
  exit 1
fi
while IFS= read -r apk; do
  echo "Verifying signing schemes: $apk"
  if [ -f "$apk.idsig" ]; then
    verify_out="$("$APKSIGNER" verify --verbose --v4-signature-file "$apk.idsig" "$apk")"
  else
    verify_out="$("$APKSIGNER" verify --verbose "$apk")"
  fi
  printf '%s\n' "$verify_out" | grep -E "Verified using v[0-9] scheme" || true
  for scheme in v2 v3 v4; do
    if ! printf '%s\n' "$verify_out" | grep -q "Verified using $scheme scheme.*: true"; then
      echo "::error::$apk is not signed with the $scheme scheme" >&2
      exit 1
    fi
  done
done <<EOF
$(find app/build/outputs/apk -name '*.apk')
EOF
if [ -n "${GITHUB_OUTPUT:-}" ]; then
  apk="$(find app/build/outputs/apk -name '*.apk' | head -n 1)"
  echo "apk_path=$SRC/$apk" >> "$GITHUB_OUTPUT"
  echo "src_dir=$SRC" >> "$GITHUB_OUTPUT"
fi
