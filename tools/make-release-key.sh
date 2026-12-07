#!/bin/sh
# make-release-key.sh [<keystore path>] : makes Duo Companion's release key and gives it to CI. Run it yourself, once: keytool asks
# for the passwords, so they never pass through anyone else. Writes the keystore (default ~/.android/duo-companion-release.jks,
# outside the repository), a git-ignored keystore.properties for local release builds, and, with the GitHub CLI signed in, the
# four repository secrets the workflow reads (RELEASE_KEYSTORE_BASE64, RELEASE_KEYSTORE_PASSWORD, RELEASE_KEY_ALIAS,
# RELEASE_KEY_PASSWORD). Keep a backup of the keystore: an app signed with a lost key can't be updated, only reinstalled.
set -eu
cd "$(git rev-parse --show-toplevel)"
ks="${1:-$HOME/.android/duo-companion-release.jks}"
alias=duocompanion
[ -e "$ks" ] && { echo "make-release-key: $ks exists already; give another path or remove it first"; exit 1; }
mkdir -p "$(dirname "$ks")"
printf 'Keystore password (6+ characters): '; stty -echo; read -r pw; stty echo; echo
keytool -genkeypair -keystore "$ks" -storetype PKCS12 -alias "$alias" -keyalg RSA -keysize 4096 -validity 10000 \
    -dname "CN=Duo Companion" -storepass "$pw" -keypass "$pw"
umask 077
printf 'storeFile=%s\nstorePassword=%s\nkeyAlias=%s\nkeyPassword=%s\n' "$ks" "$pw" "$alias" "$pw" > keystore.properties
echo "wrote $ks and keystore.properties (git-ignored)"
if command -v gh >/dev/null 2>&1 && gh auth status >/dev/null 2>&1; then
    base64 -w0 "$ks" | gh secret set RELEASE_KEYSTORE_BASE64
    printf '%s' "$pw" | gh secret set RELEASE_KEYSTORE_PASSWORD
    printf '%s' "$alias" | gh secret set RELEASE_KEY_ALIAS
    printf '%s' "$pw" | gh secret set RELEASE_KEY_PASSWORD
    echo "set the four repository secrets"
else
    echo "gh is not signed in: set RELEASE_KEYSTORE_BASE64 (base64 -w0 of the keystore), RELEASE_KEYSTORE_PASSWORD, RELEASE_KEY_ALIAS ($alias) and RELEASE_KEY_PASSWORD by hand"
fi
