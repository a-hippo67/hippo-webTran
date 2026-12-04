#!/usr/bin/env bash
# hippo-webTran APK 构建链（无 gradle）：
# aapt2 link → javac → d8（ASCII 临时目录，绕开中文路径 NPE）→ 拼包
# → apktool 解包/回编 → zipalign → apksigner 签名
# 用法：bash build_apk.sh
set -e
ANDROID_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$ANDROID_DIR"

JDK="D:/developer/Java/jdk-27.0.1.0.3/bin"
BT="D:/developer/Android/Sdk/build-tools/34.0.0"
PLAT="D:/developer/Android/Sdk/platforms/android-34/android.jar"
export PATH="$JDK:$PATH"

SRC="app/src/main"
B="C:/Users/29328/AppData/Local/Temp/webtran_build"   # 纯 ASCII 工作目录
rm -rf "$B" && mkdir -p "$B/classes"

echo "[1/7] aapt2 link（清单+版本）"
"$BT/aapt2.exe" link -o "$B/base.apk" -I "$PLAT" \
  --manifest "$SRC/AndroidManifest.xml" \
  --min-sdk-version 24 --target-sdk-version 34 \
  --version-code 1 --version-name 0.1.0

echo "[2/7] javac"
find "$SRC/java" -name "*.java" > "$B/sources.txt"
javac -source 11 -target 11 -classpath "$PLAT" -d "$B/classes" @"$B/sources.txt" \
  -encoding UTF-8 -Xlint:-options 2>&1 | grep -v "bootstrap" || true

echo "[3/7] d8 出 dex"
cd "$B"
"$BT/d8.bat" --release --lib "$PLAT" --output "$B" $(find classes -name "*.class") 2>&1 | grep -v "^$" || true
ls -la classes.dex

echo "[4/7] 拼 base.apk + classes.dex"
python - <<'PYEOF'
import zipfile
B = r"C:\Users\29328\AppData\Local\Temp\webtran_build"
with zipfile.ZipFile(f"{B}\\base.apk") as src, \
     zipfile.ZipFile(f"{B}\\unsigned.apk", "w", zipfile.ZIP_DEFLATED) as dst:
    for item in src.infolist():
        dst.writestr(item, src.read(item.filename))
    dst.write(f"{B}\\classes.dex", "classes.dex")
print("unsigned.apk ok")
PYEOF

echo "[5/7] apktool 解包再回编"
cp "$ANDROID_DIR/tools/apktool-cli.jar" "$B/apktool-cli.jar"
java -jar "$B/apktool-cli.jar" d -f -o "$B/decoded" "$B/unsigned.apk" 2>&1 | tail -2
ls "$B/decoded/smali" 2>/dev/null | head -3
java -jar "$B/apktool-cli.jar" b "$B/decoded" -o "$B/rebuilt.apk" 2>&1 | tail -2

echo "[6/7] zipalign + apksigner 签名"
"$BT/zipalign.exe" -f 4 "$B/rebuilt.apk" "$B/aligned.apk"
[ -f "$B/debug.keystore" ] || keytool -genkeypair -keystore "$B/debug.keystore" -alias webtran \
  -storepass webtran123 -keypass webtran123 -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=hippo-webTran" 2>/dev/null
"$BT/apksigner.bat" sign --ks "$B/debug.keystore" --ks-pass pass:webtran123 \
  --out "$B/signed.apk" "$B/aligned.apk"
"$BT/apksigner.bat" verify --print-certs "$B/signed.apk" | head -3

echo "[7/7] 拷回 dist 并验证"
python - <<'PYEOF'
import shutil, os
B = r"C:\Users\29328\AppData\Local\Temp\webtran_build"
dst_dir = r"D:\高晨旭\I=hippo=gcx\the documment\new\高晨旭8\others\invention\webTran\dist"
os.makedirs(dst_dir, exist_ok=True)
shutil.copy2(os.path.join(B, "signed.apk"), os.path.join(dst_dir, "hippo-webTran.apk"))
print("dist/hippo-webTran.apk ok")
PYEOF
"$BT/aapt.exe" dump badging "$B/signed.apk" | head -2
echo "完成"
