#!/usr/bin/env python3
"""Read version.properties and check that this release can update every earlier permanent one.

Android installs an update only with the same app ID, the same certificate and a version code that
is not lower. All three are compared with every earlier release tag before anything is published.
"""
import argparse
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
BASE_ID = 'io.github.russianranger.wurmlauncher'


class Refused(Exception):
    pass


def properties(text):
    return dict((part.strip() for part in line.split('=', 1)) for line in text.splitlines()
                if line.strip() and not line.startswith('#'))


def fingerprint(text):
    return ''.join(line.strip().lower() for line in text.splitlines() if not line.startswith('#')).replace(':', '')


def release(root=ROOT):
    values = properties((root / 'version.properties').read_text())
    if not re.fullmatch(r'\d+\.\d+\.\d+', values['versionName']): raise Refused('versionName must look like 0.11.0')
    if not re.fullmatch(r'[1-9]\d*', values['versionCode']): raise Refused('versionCode must be a whole number')
    if values['releaseTag'] != 'v' + values['versionName']: raise Refused('releaseTag must be v followed by versionName')
    if not re.fullmatch(re.escape(BASE_ID) + r'\.[a-z][a-z0-9]*', values['releaseApplicationId']): raise Refused('releaseApplicationId is invalid')
    notes = (root / values['releaseNotes']).resolve()
    if not notes.is_file() or root.resolve() not in notes.parents: raise Refused('releaseNotes must name a file in this repository')
    if not values['releaseTitle'].isascii(): raise Refused('releaseTitle must be plain ASCII; Gradle reads this file as well')
    return values


def git(root, *args):
    return subprocess.run(['git', '-C', str(root), *args], capture_output=True, text=True)


def check_history(values, root=ROOT):
    """Compare with every release tag that has a permanent identity. Returns their number."""
    tags = git(root, 'tag', '--list', 'v*').stdout.split()
    pin = fingerprint((root / 'signing/certificate.sha256').read_text())
    compared = 0
    for tag in tags:
        if tag == values['releaseTag']: continue
        earlier = git(root, 'show', f'{tag}:version.properties')
        if earlier.returncode: continue  # The separate preview apps before 0.11 had their own IDs and keys.
        old = properties(earlier.stdout)
        if int(values['versionCode']) <= int(old['versionCode']):
            raise Refused(f"versionCode {values['versionCode']} must be higher than {old['versionCode']} in {tag}, or phones refuse the update")
        if values['releaseApplicationId'] != old['releaseApplicationId']:
            raise Refused(f"releaseApplicationId changed since {tag}. That would install a second, empty app instead of updating")
        if pin != fingerprint(git(root, 'show', f'{tag}:signing/certificate.sha256').stdout):
            raise Refused(f'signing/certificate.sha256 changed since {tag}. Phones refuse an update signed by another key')
        compared += 1
    return compared


def find_aapt():
    if os.environ.get('AAPT'): return os.environ['AAPT']
    tools = Path(os.environ.get('ANDROID_HOME', '/nonexistent')) / 'build-tools'
    if (tools/'34.0.0/aapt2').is_file(): return str(tools/'34.0.0/aapt2')  # What this project is built with.
    versions = sorted((tuple(map(int, p.parent.name.split('.'))), p) for p in tools.glob('*/aapt2') if re.fullmatch(r'[\d.]+', p.parent.name))
    if not versions: raise Refused('Android build-tools with aapt2 are required')
    return str(versions[-1][1])


def check_apk(apk, values, permanent):
    """What phones will see: the ID, version and debuggable flag inside the APK itself."""
    badging = subprocess.run([find_aapt(), 'dump', 'badging', str(apk)], capture_output=True, text=True).stdout
    found = re.match(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", badging)
    if not found: raise Refused(f'{apk} has no readable manifest')
    diagnostics = 'Diagnostics' in Path(apk).name
    expected = (values['releaseApplicationId'] if permanent else BASE_ID + '.preview', values['versionCode'],
                values['versionName'] + ('' if permanent else '-preview') + ('-diagnostics' if diagnostics else ''))
    if found.groups() != expected: raise Refused(f'{apk} identifies as {found.groups()}, expected {expected}')
    if ('application-debuggable' in badging.splitlines()) != diagnostics: raise Refused(f'{apk}: only the diagnostics build may be debuggable')
    print(f'{Path(apk).name}: {" ".join(expected)}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--history', action='store_true', help='also compare with all earlier release tags')
    parser.add_argument('--permanent-apk', action='append', default=[], help='APK that must carry the permanent identity')
    parser.add_argument('--preview-apk', action='append', default=[], help='APK that must carry the preview identity')
    args = parser.parse_args()
    try:
        values = release()
        if args.history: print(f"Compared with {check_history(values)} earlier permanent releases")
        for apk in args.permanent_apk: check_apk(apk, values, True)
        for apk in args.preview_apk: check_apk(apk, values, False)
    except Refused as reason: raise SystemExit(f'::error file=version.properties::{reason}') from None
    print('\n'.join(f'{name}={value}' for name, value in values.items()))
    if os.environ.get('GITHUB_OUTPUT'):
        with open(os.environ['GITHUB_OUTPUT'], 'a') as output:
            for name in ('versionName', 'versionCode', 'releaseTag', 'releaseTitle', 'releaseNotes', 'releaseApplicationId'):
                output.write(f'{name}={values[name]}\n')


if __name__ == '__main__': main()
