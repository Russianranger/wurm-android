#!/usr/bin/env bash
# Creates the permanent signing key of the Wurm Android app, on this computer only.
# Run it once, ever: bash scripts/create-signing-key.sh [folder]
# Needs openssl (macOS, Linux, Git Bash on Windows, or Termux: pkg install openssl-tool).
# Nothing is uploaded. See docs/SIGNING.md for what to do with the four files it creates.
set -euo pipefail
umask 077
folder=${1:-$HOME/wurm-signing-key}
if [ -e "$folder" ]; then
  echo "$folder already exists. The app needs the same key forever, so keep using the one in it." >&2
  echo "To really start over, name another folder: bash scripts/create-signing-key.sh NEW_FOLDER" >&2
  exit 1
fi
command -v openssl >/dev/null || { echo "openssl is missing. On Termux: pkg install openssl-tool" >&2; exit 1; }
# The final folder appears only once everything in it is complete.
mkdir -p "$(dirname "$folder")"
work=$(mktemp -d "$folder.new-XXXXXX")
trap 'rm -rf "$work"' EXIT
# 40 letters and digits, so it can be pasted anywhere unchanged.
password=$(set +o pipefail; LC_ALL=C tr -dc 'A-HJ-NP-Za-km-z2-9' < /dev/urandom | head -c 40)
export WURM_KEY_PASSWORD=$password
export MSYS2_ARG_CONV_EXCL='/CN=' # Git Bash would rewrite the certificate name as a Windows path.
# The private key only ever reaches the disk encrypted.
openssl req -x509 -newkey rsa:4096 -sha256 -days 18262 -subj '/CN=Wurm for Android' \
  -passout env:WURM_KEY_PASSWORD -keyout "$work/key.pem" -out "$work/certificate.pem" 2>"$work/messages" ||
  { cat "$work/messages" >&2; exit 1; }
openssl pkcs12 -export -name wurm -inkey "$work/key.pem" -passin env:WURM_KEY_PASSWORD \
  -in "$work/certificate.pem" -passout env:WURM_KEY_PASSWORD -out "$work/wurm-signing-key.p12"
fingerprint=$(openssl x509 -in "$work/certificate.pem" -outform DER | openssl dgst -sha256 -r | cut -d' ' -f1)
openssl base64 -A -in "$work/wurm-signing-key.p12" -out "$work/WURM_SIGNING_KEYSTORE.txt"
printf %s "$password" > "$work/WURM_SIGNING_PASSWORD.txt"
printf %s "$fingerprint" > "$work/certificate.sha256.txt"
rm "$work/key.pem" "$work/certificate.pem" "$work/messages"
mv "$work" "$folder"
cat <<EOF

Your permanent signing key is in $folder

1. Copy that whole folder to a second private place now, such as a password manager or USB stick.
   Without it the installed app can never be updated again. Never share it or add it to the repository.
2. On GitHub: Settings > Secrets and variables > Actions > New repository secret. Add these two,
   each named like its file and containing exactly the text in it:
     WURM_SIGNING_KEYSTORE
     WURM_SIGNING_PASSWORD
3. Add this line to signing/certificate.sha256 in the repository. It is public and safe to share:
     $fingerprint
EOF
