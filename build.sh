#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
if [[ ! -f $sdk/platforms/android-36/android.jar && -d /opt/magicalapp/.toolchain/android-sdk ]]; then
    export ANDROID_HOME=/opt/magicalapp/.toolchain/android-sdk
    export ANDROID_SDK_ROOT=$ANDROID_HOME
fi

mkdir -p .local android/app/libs
chmod 700 .local

aar=android/app/libs/hev-socks5-tunnel.aar
if [[ ! -s $aar ]]; then
    curl -fsSL --retry 2 --remove-on-error \
        https://github.com/heiher/hev-socks5-tunnel/releases/download/2.21.0/hev-socks5-tunnel.aar \
        -o "$aar"
fi
license=android/app/src/main/assets/LICENSE-hev
if [[ ! -s $license ]]; then
    curl -fsSL --retry 2 --remove-on-error \
        https://raw.githubusercontent.com/heiher/hev-socks5-tunnel/2.21.0/LICENSE \
        -o "$license"
fi

if [[ ! -s ca.pem || ! -s android/app/src/main/assets/store/api/ooc_assistant_api_application_config_info_getMgWhiteList.json ]]; then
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
# Use legacy PKCS#12 algorithms for Android 12 and older compatibility.
openssl pkcs12 -export -inkey "$tls/leaf.key" -in "$tls/leaf.crt" \
    -certfile "$tls/chain.pem" -name store -passout pass:anyapk \
    -certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1 \
    -out android/app/src/main/assets/store/store.p12

if [[ ! -f .local/release.p12 ]]; then
    openssl rand -hex 24 > .local/sign.pass
    keytool -genkeypair -alias anyapk -keyalg RSA -keysize 3072 -validity 10000 -dname CN=AnyAPK \
        -keystore .local/release.p12 -storetype PKCS12 -storepass:file .local/sign.pass
fi

if [[ ! -v SENTRY_DSN && -f .local/sentry.env ]]; then
    SENTRY_DSN=$(sed -n 's/^SENTRY_DSN=//p' .local/sentry.env)
fi
sentry_args=()
if [[ -n ${SENTRY_DSN:-} ]]; then
    sentry_cli=$(command -v sentry || echo "$HOME/.local/bin/sentry")
    if [[ ! -x $sentry_cli ]]; then
        echo 'Sentry CLI is required to upload the release mapping' >&2
        exit 1
    fi
    mapping_uuid=$(uuidgen)
    sentry_args+=(--dart-define="SENTRY_DSN=$SENTRY_DSN"
        --dart-define="SENTRY_PROGUARD_UUID=$mapping_uuid")
fi
flutter build apk --release --target-platform android-arm64 \
    "${sentry_args[@]}" \
    --dart-define="SENTRY_RELEASE=anyapk@$(awk '/^version:/ {print $2}' pubspec.yaml)" \
    --android-project-arg=anyapkApplicationId=local.anyapk
if [[ -n ${SENTRY_DSN:-} ]]; then
    "$sentry_cli" debug-file proguard upload "${SENTRY_ORG:-julie-sapir}/${SENTRY_PROJECT:-anyapk}" \
        build/app/outputs/mapping/release/mapping.txt --uuid "$mapping_uuid" --require-one
fi
cp build/app/outputs/flutter-apk/app-release.apk AnyAPK-release.apk
du -h AnyAPK-release.apk
