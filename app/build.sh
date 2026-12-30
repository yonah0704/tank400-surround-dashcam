#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="$HOME/.local/opt/android-sdk"
BT="$SDK/build-tools/28.0.3"
JAR="$SDK/platforms/android-28/android.jar"
export JAVA_HOME="$HOME/.local/opt/jdk17/Contents/Home"
export PATH="$JAVA_HOME/bin:$BT:$PATH"
VERSION=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$ROOT/AndroidManifest.xml" | head -1)
OUT="${1:-$ROOT/out/fisheye-v${VERSION}.apk}"
KS="$ROOT/out/fisheye.keystore"
PASS=fisheyedev
BUILD="$ROOT/build"

rm -rf "$BUILD"; mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$(dirname "$OUT")"
echo "[1/5] 编译资源"
aapt2 compile --dir "$ROOT/res" -o "$BUILD/res.zip" >/dev/null
echo "[2/5] 链接清单"
aapt2 link -o "$BUILD/base.apk" -I "$JAR" --manifest "$ROOT/AndroidManifest.xml" \
    -R "$BUILD/res.zip" --java "$BUILD/gen" --auto-add-overlay >/dev/null
echo "[3/5] 编译 Java"
find "$ROOT/src" -name '*.java' > "$BUILD/sources.txt"
find "$BUILD/gen" -name 'R.java' >> "$BUILD/sources.txt"
javac -source 8 -target 8 -nowarn -bootclasspath "$JAR" -d "$BUILD/obj" @"$BUILD/sources.txt" 2>&1 \
    | grep -v 'bootstrap class path' || true
for src in "$ROOT"/src/com/car/fisheye/*.java; do
    cls=$(basename "$src" .java)
    [ -f "$BUILD/obj/com/car/fisheye/$cls.class" ] || { echo "编译失败：缺少 $cls.class"; exit 1; }
done
echo "[4/5] 生成 dex"
CLASSES=()
while IFS= read -r f; do CLASSES+=("$f"); done < <(find "$BUILD/obj" -name '*.class' | sort)
d8 --min-api 26 --lib "$JAR" --output "$BUILD/dex" "${CLASSES[@]}" >/dev/null
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
( cd "$BUILD" && zip -qj unsigned.apk dex/classes.dex )
echo "[5/5] 对齐 + 签名"
zipalign -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -storepass "$PASS" -keypass "$PASS" \
        -alias fisheye -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=fisheye, OU=dev, O=dev, L=dev, ST=dev, C=CN" >/dev/null 2>&1
fi
apksigner sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
    --out "$OUT" "$BUILD/aligned.apk"
apksigner verify --print-certs "$OUT" | head -2
echo "完成：$OUT"; ls -l "$OUT"
