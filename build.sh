#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# build.sh - Gradle-free APK builder for the VeilBridge Android app.
#
# Usage:  ./build.sh [PROJECT_DIR] [OUT_APK]
#         PROJECT_DIR defaults to <this dir>/app
#         OUT_APK     defaults to <this dir>/out/VeilBridge.apk
#
# Project layout (PROJECT_DIR):
#   AndroidManifest.xml   required, package must be io.github.phnx28.veilbridge
#   res/                  aapt2 resources (layouts, drawables, values, ...)
#   java/                 Java sources (any depth)
#   libs/                 optional *.jar / *.aar dependencies (classes only)
#   jniLibs/<abi>/*.so    optional extra native libraries
#   assets/               optional, copied verbatim into the APK
#
# Always available to the app (no Gradle needed): the WireGuard tunnel AAR
# classes + lib/arm64-v8a/*.so from ../lib/tunnel.aar, and the
# androidx.annotation / androidx.collection jars under ../lib/androidx.
#
# Environment overrides:
#   ANDROID_SDK_ROOT / ANDROID_HOME  Android SDK (default ../tools/android-sdk)
#   BUILD_TOOLS_VERSION              default 36.0.0
#   API_LEVEL                        platform android.jar level, default 36
#   MIN_SDK / TARGET_SDK             default 29 / 34
#   VERSION_CODE / VERSION_NAME      default 5 / 0.3.2
#   ABIS                             default "arm64-v8a" (space-separated list)
#   PACKAGE_NAME                     expected manifest package, default io.github.phnx28.veilbridge
#   JNI_DIR                          extra native libs dir with <abi>/*.so
#                                    subdirs; default ../jniLibs, "none" disables
#   JAVA_TARGET                      javac --release target, default 8
#   MERGE_TUNNEL_MANIFEST            default 1: inject the tunnel VpnService
#                                    declaration if the app manifest lacks it
#   AAPT2, D8, APKSIGNER, ZIPALIGN   explicit tool overrides
#   TUNNEL_AAR                       default ../lib/tunnel.aar
#   SIGNING_PROPS                    optional properties file with storeFile/storePassword/
#                                    keyAlias/keyPassword; default empty (uses out/debug.keystore)
#   ANNOTATION_URL, COLLECTION_URL   override androidx download URLs
#   KEEP_INTERMEDIATES               default 1 (set 0 to delete .build/<name>)
# ---------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [ "$#" -ge 1 ] && [ -n "$1" ]; then
  PROJECT="$1"
else
  PROJECT="$ROOT/app"
fi
if [ ! -d "$PROJECT" ]; then
  echo "ERROR: project directory not found: $PROJECT" >&2
  echo "Usage: $0 [PROJECT_DIR] [OUT_APK]" >&2
  exit 1
fi
PROJECT="$(cd "$PROJECT" && pwd)"
PROJECT_NAME="$(basename "$PROJECT")"

if [ "$#" -ge 2 ] && [ -n "$2" ]; then
  OUT="$2"
else
  OUT="$ROOT/out/VeilBridge.apk"
fi
case "$OUT" in
  /*) ;;
  *) OUT="$(pwd)/$OUT" ;;
esac

# ---------------------------------------------------------------------------
# Config
# ---------------------------------------------------------------------------
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$ROOT/../tools/android-sdk}}"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-36.0.0}"
API_LEVEL="${API_LEVEL:-36}"
BT="${BUILD_TOOLS_DIR:-$SDK/build-tools/$BUILD_TOOLS_VERSION}"
ANDROID_JAR="$SDK/platforms/android-$API_LEVEL/android.jar"

MIN_SDK="${MIN_SDK:-29}"
TARGET_SDK="${TARGET_SDK:-34}"
VERSION_CODE="${VERSION_CODE:-5}"
VERSION_NAME="${VERSION_NAME:-0.3.2}"
ABIS="${ABIS:-arm64-v8a}"
JNI_DIR="${JNI_DIR:-$ROOT/jniLibs}"
EXPECTED_PACKAGE="${PACKAGE_NAME:-io.github.phnx28.veilbridge}"
JAVA_SOURCE="${JAVA_SOURCE:-8}"
JAVA_TARGET="${JAVA_TARGET:-8}"
MERGE_TUNNEL_MANIFEST="${MERGE_TUNNEL_MANIFEST:-1}"
KEEP_INTERMEDIATES="${KEEP_INTERMEDIATES:-1}"

TUNNEL_AAR="${TUNNEL_AAR:-$ROOT/lib/tunnel.aar}"
ANNOTATION_JAR="${ANNOTATION_JAR:-$ROOT/lib/androidx/annotation-jvm-1.8.2.jar}"
COLLECTION_JAR="${COLLECTION_JAR:-$ROOT/lib/androidx/collection-1.1.0.jar}"
ANNOTATION_URL="${ANNOTATION_URL:-https://dl.google.com/dl/android/maven2/androidx/annotation/annotation-jvm/1.8.2/annotation-jvm-1.8.2.jar}"
COLLECTION_URL="${COLLECTION_URL:-https://dl.google.com/dl/android/maven2/androidx/collection/collection/1.1.0/collection-1.1.0.jar}"

SIGNING_PROPS="${SIGNING_PROPS:-}"
USING_SIGNING_PROPS=0
if [ -n "$SIGNING_PROPS" ] && [ ! -f "$SIGNING_PROPS" ]; then
  echo "ERROR: SIGNING_PROPS file not found: $SIGNING_PROPS" >&2
  exit 1
fi
read_signing_prop() {
  grep -E "^[[:space:]]*$1[[:space:]]*=" "$SIGNING_PROPS" 2>/dev/null |
    tail -n 1 |
    sed -E "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//; s/[[:space:]]*$//" || true
}
validate_signing_prop() {
  local name="$1" value="$2"
  if [ -n "$value" ] && [[ ! "$value" =~ ^[A-Za-z0-9_./:@%+=,-]+$ ]]; then
    echo "ERROR: $name contains shell metacharacters or unsupported characters" >&2
    exit 1
  fi
}
if [ -n "$SIGNING_PROPS" ] && [ -f "$SIGNING_PROPS" ]; then
  USING_SIGNING_PROPS=1
  PROPS_KS="$(read_signing_prop storeFile)"
  PROPS_KP="$(read_signing_prop storePassword)"
  PROPS_KA="$(read_signing_prop keyAlias)"
  PROPS_KEYP="$(read_signing_prop keyPassword)"
  validate_signing_prop storeFile "$PROPS_KS"
  validate_signing_prop storePassword "$PROPS_KP"
  validate_signing_prop keyAlias "$PROPS_KA"
  validate_signing_prop keyPassword "$PROPS_KEYP"
  if [ -n "$PROPS_KS" ] && [[ "$PROPS_KS" != /* ]]; then
    PROPS_KS="$ROOT/$PROPS_KS"
  fi
fi
DEBUG_KEYSTORE="${DEBUG_KEYSTORE:-${PROPS_KS:-$ROOT/out/debug.keystore}}"
KEYSTORE_PASS="${KEYSTORE_PASS:-${PROPS_KP:-}}"
KEY_ALIAS="${KEY_ALIAS:-${PROPS_KA:-androiddebugkey}}"
if [ -z "$KEYSTORE_PASS" ]; then
  echo "ERROR: KEYSTORE_PASS is required; set it in the environment or storePassword in SIGNING_PROPS" >&2
  exit 1
fi
KEY_PASS="${KEY_PASS:-${PROPS_KEYP:-$KEYSTORE_PASS}}"

for f in "$ANDROID_JAR" "$BT/d8" "$BT/apksigner"; do
  [ -e "$f" ] || { echo "ERROR: missing SDK tool: $f" >&2; exit 1; }
done
[ -f "$PROJECT/AndroidManifest.xml" ] || { echo "ERROR: no AndroidManifest.xml in $PROJECT" >&2; exit 1; }
[ -d "$PROJECT/res" ] || { echo "ERROR: no res/ directory in $PROJECT" >&2; exit 1; }
[ -f "$TUNNEL_AAR" ] || { echo "ERROR: tunnel AAR not found: $TUNNEL_AAR" >&2; exit 1; }

# The official aapt2 / zipalign binaries in the SDK are x86-64; this phone is
# arm64. Prefer the official aapt2 under qemu-user, else the Debian arm64 one.
have() { command -v "$1" >/dev/null 2>&1; }
QEMU=""
if have qemu-x86_64-static; then QEMU="qemu-x86_64-static"
elif have qemu-x86_64; then QEMU="qemu-x86_64"
fi

aapt2_run=()
if [ -n "${AAPT2:-}" ]; then
  aapt2_run=("$AAPT2")
elif [ -n "$QEMU" ] && file "$BT/aapt2" 2>/dev/null | grep -q 'x86-64'; then
  aapt2_run=("$QEMU" -L / "$BT/aapt2")
elif [ -x "$BT/aapt2" ] && "$BT/aapt2" version >/dev/null 2>&1; then
  aapt2_run=("$BT/aapt2")
elif [ -x /usr/bin/aapt2 ]; then
  aapt2_run=(/usr/bin/aapt2)
elif have aapt2; then
  aapt2_run=(aapt2)
else
  echo "ERROR: no usable aapt2 found (set AAPT2=/path/to/aapt2)" >&2; exit 1
fi

zipalign_run=()
if [ -n "${ZIPALIGN:-}" ]; then
  zipalign_run=("$ZIPALIGN")
elif [ -n "$QEMU" ] && file "$BT/zipalign" 2>/dev/null | grep -q 'x86-64'; then
  zipalign_run=("$QEMU" -L / "$BT/zipalign")
elif [ -x "$BT/zipalign" ] && ("$BT/zipalign" 2>&1 || true) | grep 'Zip alignment' >/dev/null; then
  zipalign_run=("$BT/zipalign")
elif have zipalign; then
  zipalign_run=(zipalign)
else
  echo "ERROR: no usable zipalign found (set ZIPALIGN=/path/to/zipalign)" >&2; exit 1
fi

D8_BIN="${D8:-$BT/d8}"
APKSIGNER_BIN="${APKSIGNER:-$BT/apksigner}"

# ---------------------------------------------------------------------------
# Build directory
# ---------------------------------------------------------------------------
BUILD="$ROOT/.build/$PROJECT_NAME"
rm -rf "$BUILD"
mkdir -p "$BUILD" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/libs" "$BUILD/apkroot/lib" "$(dirname "$OUT")"

say() { printf '\n[build] %s\n' "$*"; }

# ---------------------------------------------------------------------------
# Dependencies: tunnel AAR + androidx jars (downloaded once into lib/androidx)
# ---------------------------------------------------------------------------
say "Preparing dependencies"
check_sha() { # expected file
  local got
  got="$(python3 -c 'import hashlib,sys;print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$2")"
  [ "$got" = "$1" ] || return 1
}
fetch() { # url dest sha256
  if [ -s "$2" ] && check_sha "$3" "$2"; then return 0; fi
  mkdir -p "$(dirname "$2")"
  echo "  downloading $(basename "$2")"
  curl -fsSL --retry 3 --connect-timeout 20 -o "$2.part" "$1"
  if ! check_sha "$3" "$2.part"; then
    rm -f "$2.part"
    echo "ERROR: SHA-256 mismatch for $1" >&2
    exit 1
  fi
  mv "$2.part" "$2"
}
fetch "$ANNOTATION_URL" "$ANNOTATION_JAR" "9aab326d9492800991854360ac248f493ce7f7c3183519309b78ace9e240f6f6"
fetch "$COLLECTION_URL" "$COLLECTION_JAR" "632a0e5407461de774409352940e292a291037724207a787820c77daf7d33b72"

TUNNEL_AAR_SHA256="2b9c16db026496123e4db695d26d03d1958a201096c7c4c89b21077dc70f3119"
if ! check_sha "$TUNNEL_AAR_SHA256" "$TUNNEL_AAR"; then
  echo "ERROR: SHA-256 mismatch for $TUNNEL_AAR (expected $TUNNEL_AAR_SHA256)" >&2
  exit 1
fi
TUNNEL_DIR="$BUILD/tunnel"
mkdir -p "$TUNNEL_DIR"
unzip -oq "$TUNNEL_AAR" -d "$TUNNEL_DIR"
TUNNEL_CLASSES="$TUNNEL_DIR/classes.jar"
[ -f "$TUNNEL_CLASSES" ] || { echo "ERROR: $TUNNEL_AAR has no classes.jar" >&2; exit 1; }

# ---------------------------------------------------------------------------
# Native libraries: tunnel ABI libs + project jniLibs/<abi>/*.so
# ---------------------------------------------------------------------------
# Preflight: verify bundled Aether core exists (tracked in git or fetched via fetch_aether.py).
if [ "$JNI_DIR" != "none" ] && [ ! -f "$JNI_DIR/arm64-v8a/libaether.so" ] && [ ! -f "$PROJECT/jniLibs/arm64-v8a/libaether.so" ]; then
  echo "ERROR: missing jniLibs/arm64-v8a/libaether.so. Run: python3 tools/fetch_aether.py" >&2
  exit 1
fi
# Keep this in sync with tools/fetch_aether.py.
AETHER_BINARY_SHA256="116ba398d5fd83fd95732293a233ba5a5c25753620f1678ccbd096501cef72a1"
verify_native_lib() {
  local file="$1" expected="$2"
  [ -f "$file" ] || return 0
  if ! check_sha "$expected" "$file"; then
    echo "ERROR: SHA-256 mismatch for $file" >&2
    exit 1
  fi
}
for abi in $ABIS; do
  verify_native_lib "$PROJECT/jniLibs/$abi/libaether.so" "$AETHER_BINARY_SHA256"
  if [ "$JNI_DIR" != "none" ]; then
    verify_native_lib "$JNI_DIR/$abi/libaether.so" "$AETHER_BINARY_SHA256"
  fi
done
say "Staging native libraries (ABIs: $ABIS; JNI_DIR=${JNI_DIR})"
for abi in $ABIS; do
  found=0
  if [ -d "$TUNNEL_DIR/jni/$abi" ]; then
    mkdir -p "$BUILD/apkroot/lib/$abi"
    cp -f "$TUNNEL_DIR/jni/$abi"/*.so "$BUILD/apkroot/lib/$abi"/ 2>/dev/null || true
    found=1
  fi
  if [ -d "$PROJECT/jniLibs/$abi" ]; then
    mkdir -p "$BUILD/apkroot/lib/$abi"
    cp -f "$PROJECT/jniLibs/$abi"/*.so "$BUILD/apkroot/lib/$abi"/ 2>/dev/null || true
    found=1
  fi
  if [ "$JNI_DIR" != "none" ] && [ -d "$JNI_DIR/$abi" ]; then
    mkdir -p "$BUILD/apkroot/lib/$abi"
    cp -f "$JNI_DIR/$abi"/*.so "$BUILD/apkroot/lib/$abi"/ 2>/dev/null || true
    found=1
  fi
  [ "$found" = 1 ] || echo "  WARNING: no native libraries found for ABI $abi" >&2
done
find "$BUILD/apkroot/lib" -name '*.so' -printf '  %P\n' | sort

# ---------------------------------------------------------------------------
# Manifest: optionally merge the tunnel AAR's <service> into the app manifest
# (aapt2 has no manifest merger; AAR manifests are not picked up automatically)
# ---------------------------------------------------------------------------
say "Preparing manifest"
MANIFEST="$PROJECT/AndroidManifest.xml"
MANIFEST_FOR_LINK="$BUILD/AndroidManifest.xml"
if [ "$MERGE_TUNNEL_MANIFEST" = "1" ]; then
  python3 - "$MANIFEST" "$TUNNEL_DIR/AndroidManifest.xml" "$MANIFEST_FOR_LINK" <<'PY'
import re, sys
app_path, aar_path, out_path = sys.argv[1:4]
app = open(app_path, encoding="utf-8").read()
aar = open(aar_path, encoding="utf-8").read()
marker = "GoBackend$VpnService"
if marker in app:
    open(out_path, "w", encoding="utf-8").write(app)
    print("  tunnel VpnService already present in app manifest")
else:
    blocks = re.findall(r"<service\b[^>]*>.*?</service>", aar, re.S)
    block = next((b for b in blocks if marker in b), None)
    if block is None:
        sys.stderr.write("ERROR: could not find GoBackend$VpnService in tunnel AAR manifest\n")
        sys.exit(1)
    end = app.rfind("</application>")
    if end < 0:
        sys.stderr.write("ERROR: app manifest has no </application>\n")
        sys.exit(1)
    merged = app[:end] + "\n    <!-- merged from tunnel.aar by build.sh -->\n    " + block.strip() + "\n" + app[end:]
    open(out_path, "w", encoding="utf-8").write(merged)
    print("  merged tunnel VpnService into manifest")
PY
else
  cp -f "$MANIFEST" "$MANIFEST_FOR_LINK"
fi

# Package check (R.java is generated into the manifest package).
PKG="$(grep -m1 -o 'package="[^"]*"' "$MANIFEST_FOR_LINK" | head -1 | sed 's/^package="//; s/"$//' || true)"
if [ "$PKG" != "$EXPECTED_PACKAGE" ]; then
  echo "ERROR: manifest package is '$PKG', expected '$EXPECTED_PACKAGE' (override with PACKAGE_NAME=...)" >&2
  exit 1
fi
if ! grep -q 'android.permission.INTERNET' "$MANIFEST_FOR_LINK"; then
  echo "  WARNING: no android.permission.INTERNET in manifest; WireGuard will not be able to reach endpoints" >&2
fi

# ---------------------------------------------------------------------------
# Resources: aapt2 compile + link (generates R.java)
# ---------------------------------------------------------------------------
say "aapt2 compile"
"${aapt2_run[@]}" compile --dir "$PROJECT/res" -o "$BUILD/res.zip"

say "aapt2 link"
"${aapt2_run[@]}" link \
  -o "$BUILD/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$MANIFEST_FOR_LINK" \
  --java "$BUILD/gen" \
  --min-sdk-version "$MIN_SDK" \
  --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --auto-add-overlay \
  "$BUILD/res.zip"

# ---------------------------------------------------------------------------
# Dependencies list: tunnel classes + androidx + project libs/*.jar|*.aar
# ---------------------------------------------------------------------------
say "Collecting dependency jars"
DEP_JARS=("$TUNNEL_CLASSES" "$ANNOTATION_JAR" "$COLLECTION_JAR")
if [ -d "$PROJECT/libs" ]; then
  for jar in "$PROJECT"/libs/*.jar; do
    [ -f "$jar" ] && DEP_JARS+=("$jar")
  done
  for aar in "$PROJECT"/libs/*.aar; do
    [ -f "$aar" ] || continue
    adir="$BUILD/libs/$(basename "$aar" .aar)"
    mkdir -p "$adir"
    unzip -oq "$aar" -d "$adir"
    if [ -f "$adir/classes.jar" ]; then
      DEP_JARS+=("$adir/classes.jar")
    fi
    if [ -d "$adir/res" ]; then
      echo "  WARNING: $aar has resources; only classes.jar is used (resources from project AARs are NOT merged)" >&2
    fi
  done
fi
for j in "${DEP_JARS[@]}"; do echo "  $(basename "$j")"; done

# javac classpath
CP="$ANDROID_JAR"
for j in "${DEP_JARS[@]}"; do CP="$CP:$j"; done

# ---------------------------------------------------------------------------
# javac: app sources + generated R.java
# ---------------------------------------------------------------------------
say "javac (source/target $JAVA_SOURCE/$JAVA_TARGET)"
SOURCES="$BUILD/sources.txt"
: > "$SOURCES"
if [ -d "$PROJECT/java" ]; then
  find "$PROJECT/java" -name '*.java' -type f | sort >> "$SOURCES"
else
  echo "  WARNING: no java/ directory in $PROJECT" >&2
fi
find "$BUILD/gen" -name '*.java' -type f | sort >> "$SOURCES"
[ -s "$SOURCES" ] || { echo "ERROR: no Java sources found" >&2; exit 1; }

javac --release "$JAVA_TARGET" \
  -encoding UTF-8 -Xlint:-options \
  -classpath "$CP" \
  -d "$BUILD/classes" \
  @"$SOURCES"

jar cf "$BUILD/app.jar" -C "$BUILD/classes" .

# ---------------------------------------------------------------------------
# Merge all dependency jars into one jar (d8 rejects duplicate named classes,
# e.g. if the project also ships the same androidx jar).
# ---------------------------------------------------------------------------
say "Merging dependency classes"
python3 - "$BUILD/deps.jar" "${DEP_JARS[@]}" <<'PY'
import sys, zipfile
out, inputs = sys.argv[1], sys.argv[2:]
seen, dups = set(), 0
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for p in inputs:
        with zipfile.ZipFile(p) as src:
            for n in src.namelist():
                if not n.endswith(".class") or n.startswith("META-INF/"):
                    continue
                if n.rsplit("/", 1)[-1] == "module-info.class":
                    continue
                if n in seen:
                    dups += 1
                    continue
                seen.add(n)
                z.writestr(n, src.read(n))
print("  classes=%d duplicate_classes_skipped=%d" % (len(seen), dups))
PY

# ---------------------------------------------------------------------------
# d8 -> classes*.dex
# ---------------------------------------------------------------------------
say "d8"
"$D8_BIN" --release --min-api "$MIN_SDK" --lib "$ANDROID_JAR" --output "$BUILD/dex" \
  "$BUILD/app.jar" "$BUILD/deps.jar"
ls -lh "$BUILD/dex"/classes*.dex | sed 's/^/  /'

# ---------------------------------------------------------------------------
# Package: base apk from aapt2 link + classes*.dex + lib/ + assets
# ---------------------------------------------------------------------------
say "Packaging APK"
UNALIGNED="$BUILD/unsigned-unaligned.apk"
cp -f "$BUILD/base.apk" "$UNALIGNED"
(cd "$BUILD/dex" && zip -q -X "$UNALIGNED" classes*.dex)
if find "$BUILD/apkroot/lib" -name '*.so' -print -quit 2>/dev/null | grep -q .; then
  (cd "$BUILD/apkroot" && zip -q -X -r "$UNALIGNED" lib)
fi
if [ -d "$PROJECT/assets" ]; then
  (cd "$PROJECT" && zip -q -X -r "$UNALIGNED" assets)
fi
# Bundle top-level VeilBridge and WireGuard license texts into APK assets/licenses/.
EXTRA_LIC="$BUILD/extra_assets/assets/licenses"
mkdir -p "$EXTRA_LIC"
[ -f "$ROOT/LICENSE" ] && cp -f "$ROOT/LICENSE" "$EXTRA_LIC/VeilBridge-LICENSE-GPL3.txt"
[ -f "$ROOT/THIRD_PARTY_NOTICES.md" ] && cp -f "$ROOT/THIRD_PARTY_NOTICES.md" "$EXTRA_LIC/VeilBridge-THIRD-PARTY-NOTICES.md"
[ -f "$ROOT/lib/LICENSE-tunnel-apache2.txt" ] && cp -f "$ROOT/lib/LICENSE-tunnel-apache2.txt" "$EXTRA_LIC/wireguard-tunnel-APACHE2.txt"
(cd "$BUILD/extra_assets" && zip -q -X -r "$UNALIGNED" assets)

say "zipalign"
ALIGNED="$BUILD/aligned.apk"
"${zipalign_run[@]}" -f -p 4 "$UNALIGNED" "$ALIGNED"

# ---------------------------------------------------------------------------
# Debug signing
# ---------------------------------------------------------------------------
say "Signing"
if [ ! -f "$DEBUG_KEYSTORE" ] && [ "$USING_SIGNING_PROPS" = "1" ]; then
  echo "ERROR: signing.properties keystore not found: $DEBUG_KEYSTORE" >&2
  exit 1
fi
export KEYSTORE_PASS KEY_PASS
if [ ! -f "$DEBUG_KEYSTORE" ]; then
  echo "  generating debug keystore: $DEBUG_KEYSTORE"
  mkdir -p "$(dirname "$DEBUG_KEYSTORE")"
  keytool -genkeypair -v \
    -keystore "$DEBUG_KEYSTORE" \
    -storetype PKCS12 \
    -storepass:env KEYSTORE_PASS \
    -keypass:env KEY_PASS \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi

"$APKSIGNER_BIN" sign \
  --ks "$DEBUG_KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "env:KEYSTORE_PASS" \
  --key-pass "env:KEY_PASS" \
  --out "$OUT" \
  "$ALIGNED"

"$APKSIGNER_BIN" verify --print-certs "$OUT"

PUBLISH_DIR="${PUBLISH_DIR:-none}"
if [ "$PUBLISH_DIR" != "none" ] && { [ -d "$PUBLISH_DIR" ] || mkdir -p "$PUBLISH_DIR" 2>/dev/null; }; then
  DEST="$PUBLISH_DIR/VeilBridge.apk"
  if [ "$(readlink -f "$OUT")" != "$(readlink -f "$DEST")" ]; then
    TMP_DST="$DEST.tmp.$$"
    cp -f "$OUT" "$TMP_DST" && mv -f "$TMP_DST" "$DEST"
    chmod 644 "$DEST" 2>/dev/null || true
    echo "  published: $DEST"
  fi
fi

# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------
say "Done"
echo "  APK:      $OUT"
echo "  size:     $(du -h "$OUT" | cut -f1)"
echo "  sha256:   $(sha256sum "$OUT" | cut -d' ' -f1)"
echo "  deps:     tunnel AAR + androidx.annotation 1.8.2 + androidx.collection 1.1.0 + ${#DEP_JARS[@]} jars total"
echo "  native:   $(find "$BUILD/apkroot/lib" -name '*.so' | wc -l | tr -d ' ') .so files, ABIs: $ABIS"
echo "  manifest: $MANIFEST_FOR_LINK"
echo "  R.java:   $(find "$BUILD/gen" -name 'R.java' | head -1)"
if [ "$KEEP_INTERMEDIATES" = "1" ]; then
  echo "  intermediates: $BUILD (kept; set KEEP_INTERMEDIATES=0 to delete after a successful build)"
else
  rm -rf "$BUILD"
  echo "  intermediates: removed"
fi
