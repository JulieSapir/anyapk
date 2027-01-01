#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
[[ -f $sdk/platforms/android-36/android.jar ]] || sdk=/opt/magicalapp/.toolchain/android-sdk
bt=$sdk/build-tools/36.0.0
android=$sdk/platforms/android-36/android.jar
rm -rf build/classes build/apk build/gen build/res.zip build/app.apk build/aligned.apk
mkdir -p build/classes build/apk/lib build/gen

aar=build/hev-socks5-tunnel.aar
if [[ ! -s $aar ]]; then
    if [[ -s ../build/hev-socks5-tunnel.aar ]]; then
        cp ../build/hev-socks5-tunnel.aar "$aar"
    else
        curl -fsSL --retry 2 --remove-on-error \
            https://github.com/heiher/hev-socks5-tunnel/releases/download/2.21.0/hev-socks5-tunnel.aar \
            -o "$aar"
    fi
fi
unzip -p "$aar" classes.jar > build/hev.jar
unzip -oq "$aar" 'jni/*/*.so' -d build
cp -r build/jni/. build/apk/lib/

"$bt/aapt2" compile --dir src/main/res -o build/res.zip
"$bt/aapt2" link -I "$android" --manifest src/main/AndroidManifest.xml \
    --version-code 1 --version-name 1.0 --java build/gen \
    -A src/main/assets -o build/app.apk build/res.zip
javac --release 11 -encoding UTF-8 -classpath "$android:build/hev.jar" -d build/classes \
    src/main/java/local/forwarder/*.java build/gen/local/forwarder/R.java
"$bt/d8" --release --min-api 26 --lib "$android" --output build/apk \
    build/hev.jar build/classes/local/forwarder/*.class
(cd build/apk && zip -qr ../app.apk classes.dex lib)
"$bt/zipalign" -f -P 16 4 build/app.apk build/aligned.apk

if [[ ! -f .local/release.p12 ]]; then
    mkdir -p .local
    chmod 700 .local
    openssl rand -hex 24 > .local/sign.pass
    keytool -genkeypair -alias forwarder -keyalg RSA -keysize 3072 -validity 10000 \
        -dname CN=Forwarder -keystore .local/release.p12 -storetype PKCS12 \
        -storepass:file .local/sign.pass
fi
"$bt/apksigner" sign --ks .local/release.p12 --ks-pass file:.local/sign.pass \
    --v4-signing-enabled false --out Forwarder.apk build/aligned.apk
du -h Forwarder.apk
