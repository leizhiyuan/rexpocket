#!/bin/sh
# Checks the signing-key rotation the Release workflow uses, with throwaway keys and a throwaway
# APK: a release signed by the old key alone, then the APK the workflow re-signs in place with the
# active (new) key and the lineage that proves it descends from the old one. minSdk is 28, so every
# device verifies v3 (Android 9 and up) and the new key alone signs the APK: v1, v2, v3.1 and v4
# stay off, and --rotation-min-sdk-version 28 keeps the rotation in the v3 block, which is what
# Android 9 to 12 read. The old key makes the lineage, it does not sign, so CI never needs its
# keystore. It also holds the two `apksigner sign` behaviours the workflow depends on: that without
# --rotation-min-sdk-version 28 the new key alone covers no signer for Android 9 to 12 (apksigner
# wants one that targets SDK version 28), and that signing with the new key alone is refused while
# v1/v2 signing is on, because their oldest signer is the old key. What a device's package manager
# does with an installed APK and a lineage is not something apksigner can show: an update over an
# installed build needs `adb install -r` on real platforms.
#
#   tools/check-signing-lineage.sh
set -eu

: "${ANDROID_HOME:?set ANDROID_HOME}"
# Check with the build-tools the Release workflow pins, or the newest installed on this machine.
: "${BUILD_TOOLS:=36.1.0}"
build_tools="$ANDROID_HOME/build-tools/$BUILD_TOOLS"
[ -x "$build_tools/apksigner" ] || build_tools=$(ls -d "$ANDROID_HOME"/build-tools/*/ 2>/dev/null | tail -1)
APKSIGNER=${APKSIGNER:-${build_tools%/}/apksigner}
AAPT2=${AAPT2:-${build_tools%/}/aapt2}
ANDROID_JAR=${ANDROID_JAR:-$(ls "$ANDROID_HOME"/platforms/*/android.jar 2>/dev/null | tail -1)}
[ -x "$APKSIGNER" ] || { echo "no apksigner: set APKSIGNER" >&2; exit 2; }
[ -x "$AAPT2" ] || { echo "no aapt2 under $ANDROID_HOME/build-tools" >&2; exit 2; }
[ -f "${ANDROID_JAR:-}" ] || { echo "no android.jar under $ANDROID_HOME/platforms" >&2; exit 2; }
echo "checking with $APKSIGNER"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

# The certificate the APK presents on the given API levels, as the digest the workflow pins.
cert_at() {
    "$APKSIGNER" verify --min-sdk-version "$1" --max-sdk-version "$2" --print-certs "$3" 2>/dev/null \
        | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -1 | tr -d ':' | tr 'A-Z' 'a-z'
}
# The first and last certificate of the lineage the APK carries, as the same kind of digest.
lineage_cert() { # lineage_cert <apk> <first|last>
    if [ "$2" = first ]; then
        "$APKSIGNER" lineage --in "$1" --print-certs 2>/dev/null \
            | sed -n 's/^Signer #1 in lineage certificate SHA-256 digest: //p'
    else
        "$APKSIGNER" lineage --in "$1" --print-certs 2>/dev/null \
            | sed -n 's/^Signer #[0-9][0-9]* in lineage certificate SHA-256 digest: //p' | tail -1
    fi | tr -d ':' | tr 'A-Z' 'a-z'
}
# The schemes the verifier used over a range of API levels, as a comma separated list.
verified_with() {
    "$APKSIGNER" verify -v --min-sdk-version "$1" --max-sdk-version "$2" "$3" 2>/dev/null \
        | sed -n 's/^Verified using \(v[0-9.]*\) scheme.*: true$/\1/p' | tr '\n' ','
}

fail=0
expect() { # expect <what> <want> <got>
    if [ "$2" = "$3" ]; then echo "ok: $1"; else echo "$1: want $2, got $3" >&2; fail=1; fi
}

keytool -genkeypair -keystore old.jks -storepass oldpass -keypass oldpass -alias old \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug, O=Android, C=US" 2>/dev/null
keytool -genkeypair -keystore new.jks -storepass newpass -keypass newpass -alias new \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=RexPocket, O=RexPocket, C=US" 2>/dev/null

cat > AndroidManifest.xml <<'MANIFEST'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.rexpocket.signing">
    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="35"/>
    <application android:hasCode="false"/>
</manifest>
MANIFEST
"$AAPT2" link -o base.apk --manifest AndroidManifest.xml -I "$ANDROID_JAR"

# What the last release is: the old key, alone, the way Gradle signed it.
"$APKSIGNER" sign --ks old.jks --ks-pass pass:oldpass --ks-key-alias old --key-pass pass:oldpass \
    --out released.apk base.apk
old=$(cert_at 28 32 released.apk)

# What the new key alone presents, so assertions below compare rotated.apk against new.jks.
"$APKSIGNER" sign --ks new.jks --ks-pass pass:newpass --ks-key-alias new --key-pass pass:newpass \
    --out new-only.apk base.apk
new=$(cert_at 28 32 new-only.apk)

# The lineage, then the release that rotates: Gradle signs the APK with the new key first, and the
# workflow re-signs it in place with the same key and the lineage, v3 alone, so it carries the new
# certificate for Android 9 and up plus the proof it descends from the old one.
"$APKSIGNER" rotate --out lineage.bin \
    --old-signer --ks old.jks --ks-pass pass:oldpass --ks-key-alias old \
    --new-signer --ks new.jks --ks-pass pass:newpass --ks-key-alias new
cp new-only.apk rotated.apk
"$APKSIGNER" sign --ks new.jks --ks-pass pass:newpass --ks-key-alias new --key-pass pass:newpass \
    --lineage lineage.bin \
    --v1-signing-enabled false --v2-signing-enabled false \
    --rotation-min-sdk-version 28 --v4-signing-enabled false rotated.apk

expect "both certificates were read from the APKs" "yes" \
    "$([ -n "$old" ] && [ -n "$new" ] && echo yes || echo no)"
expect "the rotation changed who signs the app" "yes" \
    "$([ "$old" != "$new" ] && echo yes || echo no)"
expect "Android 9 to 12 verify against the new certificate" "$new" "$(cert_at 28 32 rotated.apk)"
expect "Android 13 and up verify against the new certificate" "$new" "$(cert_at 33 10000 rotated.apk)"
expect "Android 9 and up verify with v3 alone, never v1/v2/v3.1" "v3," "$(verified_with 28 10000 rotated.apk)"
expect "the APK carries a lineage from the old certificate" "$old" "$(lineage_cert rotated.apk first)"
expect "the lineage the APK carries ends at the new certificate" "$new" "$(lineage_cert rotated.apk last)"

# The lineage has to carry the install over: same app data, and no way back to a lower versionCode.
caps=$("$APKSIGNER" lineage --in rotated.apk --print-certs -v)
expect "the lineage keeps the installed data" "yes" \
    "$(echo "$caps" | grep -q 'Has installed data capability *: *true' \
        && ! echo "$caps" | grep -q 'Has installed data capability *: *false' \
        && echo yes || echo no)"
expect "the lineage leaves rollback to the old key off" "yes" \
    "$(echo "$caps" | grep -q 'Has rollback capability *: *false' \
        && ! echo "$caps" | grep -q 'Has rollback capability *: *true' \
        && echo yes || echo no)"

# Without the flag the new key alone targets the v3.1 block (Android 13 and up), which leaves no
# signer for the v3 range Android 9 to 12 read, so the sign fails instead of shipping an APK that
# would not install there.
if reason=$("$APKSIGNER" sign --ks new.jks --ks-pass pass:newpass --ks-key-alias new \
    --key-pass pass:newpass --lineage lineage.bin \
    --v1-signing-enabled false --v2-signing-enabled false --v4-signing-enabled false \
    --out untargeted.apk base.apk 2>&1); then
    echo "apksigner signed without --rotation-min-sdk-version 28; check where the rotation landed" >&2
    fail=1
else
    case "$reason" in
        *"SDK version 28"*|*"targeted signer"*)
            echo "ok: without --rotation-min-sdk-version 28 the new key covers no signer for Android 9 to 12" ;;
        *) echo "apksigner refused for another reason: $reason" >&2; fail=1 ;;
    esac
fi

# apksigner refuses the new key alone while v1/v2 must be signed, so the workflow cannot leave the
# old key in those schemes: it turns v1/v2 off instead, and minSdk 28 means nothing reads them.
if reason=$("$APKSIGNER" sign --ks new.jks --ks-pass pass:newpass --ks-key-alias new \
    --key-pass pass:newpass --lineage lineage.bin --rotation-min-sdk-version 28 \
    --v4-signing-enabled false --out refused.apk base.apk 2>&1); then
    echo "apksigner signed with the new key alone; the v1/v2 schemes no longer carry the old key" >&2
    fail=1
else
    case "$reason" in
        *"oldest signer"*) echo "ok: apksigner refuses the new key alone while v1/v2 signing is on" ;;
        *) echo "apksigner refused for another reason: $reason" >&2; fail=1 ;;
    esac
fi

exit $fail
