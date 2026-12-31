#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
[[ -f $sdk/platforms/android-36/android.jar ]] || sdk=/opt/magicalapp/.toolchain/android-sdk
bt=$sdk/build-tools/36.0.0
android=$sdk/platforms/android-36/android.jar
rm -rf build/classes build/apk build/gen
mkdir -p .local build/{assets,classes,apk/lib,gen}
chmod 700 .local build

aar=build/hev-socks5-tunnel.aar
if [[ ! -s $aar ]]; then
    curl -fsSL --retry 2 --remove-on-error https://github.com/heiher/hev-socks5-tunnel/releases/download/2.21.0/hev-socks5-tunnel.aar -o "$aar"
fi
if [[ ! -s build/assets/LICENSE-hev ]]; then
    curl -fsSL --retry 2 --remove-on-error https://raw.githubusercontent.com/heiher/hev-socks5-tunnel/2.21.0/LICENSE -o build/assets/LICENSE-hev
fi
unzip -p "$aar" classes.jar > build/hev.jar
unzip -oq "$aar" 'jni/*/*.so' -d build
cp -r build/jni/. build/apk/lib/

if [[ ! -d src/main/assets/store/api ]]; then
    echo "missing src/main/assets/store" >&2
    exit 1
fi
rm -rf build/assets/store
mkdir -p build/assets/store
cp -R src/main/assets/store/. build/assets/store/

if [[ ! -s ca.pem || ! -s src/main/assets/store/api/ooc_assistant_api_application_config_info_getMgWhiteList.json ]]; then
    echo "missing ca.pem or store fixtures" >&2
    exit 1
fi
tls=.local/tls
rm -rf "$tls"
mkdir -p "$tls/ca/newcerts"
chmod 700 "$tls"
openssl pkey -in ca.pem -out "$tls/ca.key"
chmod 600 "$tls/ca.key"
openssl x509 -in ca.pem -out "$tls/ca.crt"
awk '/-----BEGIN CERTIFICATE-----/{p=1} p{print} /-----END CERTIFICATE-----/{p=0}' \
    ca.pem > "$tls/chain.pem"
openssl ecparam -name prime256v1 -genkey -noout -out "$tls/leaf.key"
openssl req -new -key "$tls/leaf.key" -subj "/CN=*.chujingapp.com" \
    -out "$tls/leaf.csr"
cat > "$tls/leaf.cnf" <<'EOF'
[ ca ]
default_ca = CA_default

[ CA_default ]
dir = .local/tls/ca
database = $dir/index.txt
new_certs_dir = $dir/newcerts
certificate = .local/tls/ca.crt
private_key = .local/tls/ca.key
serial = $dir/serial
default_md = sha384
default_days = 3650
default_crl_days = 30
policy = policy_any
unique_subject = no
copy_extensions = none
x509_extensions = v3_leaf

[ policy_any ]
commonName = supplied

[ v3_leaf ]
basicConstraints = critical, CA:FALSE
keyUsage = critical, digitalSignature
extendedKeyUsage = serverAuth
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid,issuer
subjectAltName = @alt_names

[ alt_names ]
DNS.1 = *.chujingapp.com
DNS.2 = chujingapp.com
DNS.3 = *.chujingservice.com
DNS.4 = chujingservice.com
EOF
: > "$tls/ca/index.txt"
openssl rand -hex 16 > "$tls/ca/serial"
openssl ca -batch -config "$tls/leaf.cnf" -extensions v3_leaf \
    -startdate 250501000000Z -enddate 350428000000Z \
    -in "$tls/leaf.csr" -out "$tls/leaf.crt" -notext
openssl pkcs12 -export -inkey "$tls/leaf.key" -in "$tls/leaf.crt" \
    -certfile "$tls/chain.pem" -name store -passout pass:anyapk \
    -out build/assets/store/store.p12

"$bt/aapt2" compile --dir src/main/res -o build/icons.zip
random_package="com.r$(openssl rand -hex 5).a$(openssl rand -hex 5)"
echo "Random package: $random_package"
"$bt/aapt2" link -I "$android" --manifest src/main/AndroidManifest.xml --version-code 3 --version-name 1.2 \
    --rename-manifest-package "$random_package" --custom-package local.anyapk \
    --java build/gen -A build/assets -o build/app.apk build/icons.zip
javac --release 11 -encoding UTF-8 -classpath "$android:build/hev.jar" -d build/classes \
    src/main/java/local/anyapk/*.java build/gen/local/anyapk/R.java
"$bt/d8" --release --min-api 26 --lib "$android" --output build/apk build/hev.jar build/classes/local/anyapk/*.class
(cd build/apk && zip -qr ../app.apk classes.dex lib)
"$bt/zipalign" -f -P 16 4 build/app.apk build/aligned.apk
if [[ ! -f .local/release.p12 ]]; then
    openssl rand -hex 24 > .local/sign.pass
    keytool -genkeypair -alias anyapk -keyalg RSA -keysize 3072 -validity 10000 -dname CN=AnyAPK \
        -keystore .local/release.p12 -storetype PKCS12 -storepass:file .local/sign.pass
fi
"$bt/apksigner" sign --ks .local/release.p12 --ks-pass file:.local/sign.pass --v4-signing-enabled false \
    --out AnyAPK-release.apk build/aligned.apk
du -h AnyAPK-release.apk
