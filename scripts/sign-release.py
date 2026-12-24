#!/usr/bin/env python3
"""Sign the release APKs with the app's permanent key, and prove the result.

Only the release job runs this, after every build step, so no build code ever sees the key. It
comes from the GitHub Actions secrets WURM_SIGNING_KEYSTORE (the PKCS12 file as base64) and
WURM_SIGNING_PASSWORD. See docs/SIGNING.md.
"""
import argparse
import base64
import binascii
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PIN = ROOT / 'signing/certificate.sha256'
MIN_SDK = '33'


class Refused(Exception):
    """A reason the operator can act on."""


def pinned(path):
    lines = [line.strip().replace(':', '').lower() for line in path.read_text().splitlines() if not line.startswith('#') and line.strip()]
    if len(lines) > 1 or any(not re.fullmatch('[0-9a-f]{64}', line) for line in lines):
        raise Refused('signing/certificate.sha256 must contain exactly one SHA-256 fingerprint')
    return lines[0] if lines else None


def find_apksigner():
    """The version this project is built with if it is installed, otherwise the newest."""
    if os.environ.get('APKSIGNER'): return os.environ['APKSIGNER']
    tools = Path(os.environ.get('ANDROID_HOME', '/nonexistent')) / 'build-tools'
    if (tools/'34.0.0/apksigner').is_file(): return str(tools/'34.0.0/apksigner')
    versions = sorted((tuple(map(int, p.parent.name.split('.'))), p) for p in tools.glob('*/apksigner') if re.fullmatch(r'[\d.]+', p.parent.name))
    found = str(versions[-1][1]) if versions else shutil.which('apksigner')
    if not found: raise Refused('Android build-tools with apksigner are required')
    return found


def run(args, env, problem):
    result = subprocess.run(list(map(str, args)), env=env, capture_output=True, text=True)
    if result.returncode:
        details = (result.stderr.strip() or result.stdout.strip() or 'no details').splitlines()
        print('\n'.join(details[-30:]))
        raise Refused(f'{problem}: {details[0]}')
    return result.stdout


def open_key(folder, env):
    """Decode the secret, and return its file, alias and certificate fingerprint."""
    encoded, password = env.get('WURM_SIGNING_KEYSTORE', ''), env.get('WURM_SIGNING_PASSWORD', '')
    if not encoded.strip() or not password:
        raise Refused('The permanent signing key is not set up. Create it once with scripts/create-signing-key and add '
                      'the repository secrets WURM_SIGNING_KEYSTORE and WURM_SIGNING_PASSWORD. See docs/SIGNING.md')
    env['WURM_SIGNING_PASSWORD'] = password.strip()  # Pasting a file can add a line break.
    key = folder / 'key.p12'
    try: contents = base64.b64decode(''.join(encoded.split()), validate=True)
    except binascii.Error: raise Refused('WURM_SIGNING_KEYSTORE is not the text of WURM_SIGNING_KEYSTORE.txt') from None
    os.close(os.open(key, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))
    key.write_bytes(contents)
    store = ['-keystore', key, '-storetype', 'PKCS12', '-storepass:env', 'WURM_SIGNING_PASSWORD', '-J-Duser.language=en']
    listing = run(['keytool', '-list', '-v', *store], env, 'The signing key could not be opened with WURM_SIGNING_PASSWORD')
    aliases = re.findall(r'^Alias name: (.+)$', listing, re.MULTILINE)
    if len(aliases) != 1 or 'Entry type: PrivateKeyEntry' not in listing: raise Refused('The key file must contain exactly one private key')
    certificate = subprocess.run(['keytool', '-exportcert', '-alias', aliases[0], *map(str, store)], env=env, capture_output=True, check=True).stdout
    return key, aliases[0], hashlib.sha256(certificate).hexdigest()


def contents(apk):
    with zipfile.ZipFile(apk) as archive: return {entry.filename: (entry.CRC, entry.file_size) for entry in archive.infolist()}


def sign(folder, certificate=PIN):
    unsigned = sorted(folder.glob('*-unsigned.apk'))
    if not unsigned: raise Refused(f'No unsigned APKs in {folder}')
    expected = pinned(certificate)
    env, apksigner = dict(os.environ), find_apksigner()
    with tempfile.TemporaryDirectory(prefix='wurm-signing-') as private:
        key, alias, fingerprint = open_key(Path(private), env)
        if expected is None:
            raise Refused(f'signing/certificate.sha256 has no fingerprint yet. If this is the key you will keep forever, commit this line to it: {fingerprint}')
        if fingerprint != expected:
            raise Refused(f'This is not the permanent key. signing/certificate.sha256 expects {expected}, but the secret holds {fingerprint}. '
                          'Phones would refuse the update. Restore the original key from your backup')
        for source in unsigned:
            target = source.with_name(source.name.replace('-unsigned', ''))
            run([apksigner, 'sign', '--ks', key, '--ks-type', 'PKCS12', '--ks-key-alias', alias,
                 '--ks-pass', 'env:WURM_SIGNING_PASSWORD', '--key-pass', 'env:WURM_SIGNING_PASSWORD', '--min-sdk-version', MIN_SDK,
                 '--v1-signing-enabled', 'false', '--v2-signing-enabled', 'true', '--v3-signing-enabled', 'true', '--v4-signing-enabled', 'false',
                 '--out', target, source], env, f'Signing {source.name} failed')
            report = run([apksigner, 'verify', '--min-sdk-version', MIN_SDK, '--print-certs', target], env, f'{target.name} does not verify')
            if set(re.findall(r'certificate SHA-256 digest: ([0-9a-f]{64})', report)) != {expected}: raise Refused(f'{target.name} has an unexpected signer')
            if contents(source) != contents(target): raise Refused(f'Signing changed the contents of {target.name}')
            source.unlink()
            print(f'Signed {target.name} with the key {expected}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path, help='folder with the *-unsigned.apk files of the build job')
    parser.add_argument('--certificate', type=Path, default=PIN, help='expected fingerprint; pull requests rehearse with a throwaway key')
    args = parser.parse_args()
    try: sign(args.folder, args.certificate)
    except Refused as reason: raise SystemExit(f'::error::{reason}') from None


if __name__ == '__main__': main()
