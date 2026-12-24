"""The rules that let one installed app keep receiving updates: version, ID, key and page size."""
import importlib.util
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, ROOT/'scripts'/file)
    module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
    return module


class ReleaseVersionTest(unittest.TestCase):
    def setUp(self):
        self.check = load('check_release', 'check-release.py')
        work = tempfile.TemporaryDirectory(); self.addCleanup(work.cleanup)
        self.root = Path(work.name); (self.root/'signing').mkdir(); (self.root/'notes.md').write_text('notes')
        subprocess.run(['git', 'init', '-q', str(self.root)], check=True)
        self.git('config', 'user.name', 'test'); self.git('config', 'user.email', 'test@localhost'); self.git('config', 'commit.gpgsign', 'false')

    def git(self, *args): subprocess.run(['git', '-C', str(self.root), *args], check=True, capture_output=True)

    def write(self, name='0.11.0', code=68, pin='a'*64, app='.app', tag=None, title='Wurm'):
        (self.root/'version.properties').write_text(f'# comment\nversionName={name}\nversionCode={code}\nreleaseTag={tag or "v"+name}\n'
            f'releaseTitle={title}\nreleaseNotes=notes.md\nreleaseApplicationId={self.check.BASE_ID}{app}\n')
        (self.root/'signing/certificate.sha256').write_text(f'# comment\n{pin}\n')

    def publish(self, tag): self.git('add', '-A'); self.git('commit', '-qm', tag); self.git('tag', tag)

    def history(self): return self.check.check_history(self.check.release(self.root), self.root)

    def test_repository_release_is_consistent(self):
        values = self.check.release(ROOT)
        self.assertGreater(int(values['versionCode']), 67)  # 0.10.53, the last separate preview app.

    def test_updates_must_raise_the_code_and_keep_the_id_and_key(self):
        self.git('commit', '--allow-empty', '-qm', 'old'); self.git('tag', 'v0.10.53-allocation-stalls')  # Has no version.properties.
        self.write(); self.assertEqual(0, self.history()); self.publish('v0.11.0')
        self.assertEqual(0, self.history())  # Re-running a published release compares with others only.
        self.write('0.11.1', 69); self.assertEqual(1, self.history()); self.publish('v0.11.1')
        for changed, message in [(dict(code=69), 'must be higher than 69'), (dict(code=70, app='.other'), 'second, empty app'),
                                 (dict(code=70, pin='b'*64), 'another key')]:
            self.write('0.11.2', **changed)
            with self.assertRaisesRegex(self.check.Refused, message): self.history()
        self.write('0.11.2', 70, pin='AA:'*31+'AA'); self.assertEqual(2, self.history())  # Another way to write the same fingerprint.

    def test_malformed_version_file_is_rejected(self):
        for changed in (dict(name='0.11'), dict(code='6x'), dict(tag='v9'), dict(app=''), dict(title='Wurm \u2014 new')):
            self.write(**changed)
            with self.assertRaises(self.check.Refused, msg=str(changed)): self.check.release(self.root)


class PageSizeTest(unittest.TestCase):
    def library(self, align, relro=None, skew=0):
        """Minimal ELF headers: code at 0, writable data of 0x3000 bytes at 0x8000."""
        headers = [(1, 5, 0, 0, 0, 0x1000, 0x1000, align), (1, 6, 0x4000+skew, 0x8000, 0, 0x3000, 0x3000, align)]
        if relro: headers.append((0x6474e552, 4, 0x4000, 0x8000, 0, relro, relro, 1))
        ident = b'\x7fELF\x02\x01' + bytes(10)
        return ident + struct.pack('<HHIQQQIHHHHHH', 3, 183, 1, 0, 64, 0, 0, 64, 56, len(headers), 0, 0, 0) + b''.join(struct.pack('<IIQQQQQQ', *h) for h in headers)

    def test_alignment_and_relro_rules(self):
        problems = load('elf_pages', 'check-elf-pages.py').problems
        self.assertEqual([], problems(self.library(16384)))
        self.assertEqual([], problems(self.library(65536, relro=0x3000)))  # Fills its own segment.
        self.assertEqual([], problems(self.library(4096, relro=0x1000), 4096))
        self.assertEqual(['RELRO locks other writable data with 16384-byte pages'], problems(self.library(16384, relro=0x1000)))
        self.assertEqual(2, len(problems(self.library(16384, relro=0x1800))))  # In both page sizes.
        # The OpenGL library of 0.11.0: fine with 16 KB pages, but unusable on every other phone.
        self.assertEqual(['RELRO reaches 4096 bytes past the library with 4096-byte pages'], problems(self.library(16384, relro=0x4000)))
        self.assertEqual(2, len(problems(self.library(4096))))
        self.assertEqual(1, len(problems(self.library(16384, skew=0x1000))))
        self.assertEqual(['not a 64-bit little-endian ELF file'], problems(b'\x7fELF\x01\x01'+bytes(60)))


@unittest.skipUnless(shutil.which('keytool') and shutil.which('openssl'), 'keytool and openssl required')
class SigningKeyTest(unittest.TestCase):
    def test_created_key_opens_and_every_mismatch_is_refused_before_signing(self):
        signing = load('sign_release', 'sign-release.py')
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp); key = home/'key'
            subprocess.run(['bash', str(ROOT/'scripts/create-signing-key.sh'), str(key)], check=True, capture_output=True)
            self.assertNotEqual(0, subprocess.run(['bash', str(ROOT/'scripts/create-signing-key.sh'), str(key)], capture_output=True).returncode)
            self.assertEqual({'wurm-signing-key.p12', 'WURM_SIGNING_KEYSTORE.txt', 'WURM_SIGNING_PASSWORD.txt', 'certificate.sha256.txt'}, {p.name for p in key.iterdir()})
            self.assertTrue(all(p.stat().st_mode & 0o77 == 0 for p in key.iterdir()))
            secrets = dict(os.environ, WURM_SIGNING_KEYSTORE=(key/'WURM_SIGNING_KEYSTORE.txt').read_text()+'\n', WURM_SIGNING_PASSWORD=(key/'WURM_SIGNING_PASSWORD.txt').read_text()+'\n')
            private = home/'private'; private.mkdir()
            file, alias, fingerprint = signing.open_key(private, dict(secrets))
            self.assertEqual(((key/'certificate.sha256.txt').read_text(), 0o600), (fingerprint, file.stat().st_mode & 0o777))
            for i, (name, value, message) in enumerate([('WURM_SIGNING_KEYSTORE', '', 'not set up'), ('WURM_SIGNING_KEYSTORE', 'x!', 'not the text'), ('WURM_SIGNING_PASSWORD', 'wrong', 'could not be opened')]):
                other = home/str(i); other.mkdir()
                with self.assertRaisesRegex(signing.Refused, message): signing.open_key(other, dict(secrets, **{name: value}))
            # The pin decides before apksigner is ever started.
            release = home/'release'; release.mkdir(); (release/'Wurm-Server-unsigned.apk').write_bytes(b'')
            pin = home/'pin'
            for text, message in [('# comment\n', 'no fingerprint yet'), ('0'*64, 'not the permanent key')]:
                pin.write_text(text)
                os.environ.update(APKSIGNER='/nonexistent/apksigner', WURM_SIGNING_KEYSTORE=secrets['WURM_SIGNING_KEYSTORE'], WURM_SIGNING_PASSWORD=secrets['WURM_SIGNING_PASSWORD'])
                try:
                    with self.assertRaisesRegex(signing.Refused, message): signing.sign(release, pin)
                finally:
                    for name in ('APKSIGNER', 'WURM_SIGNING_KEYSTORE', 'WURM_SIGNING_PASSWORD'): del os.environ[name]

    def test_pin_file_accepts_common_notation_and_rejects_ambiguity(self):
        signing = load('sign_release', 'sign-release.py')
        with tempfile.TemporaryDirectory() as tmp:
            pin = Path(tmp)/'pin'
            pin.write_text('# comment\n'); self.assertIsNone(signing.pinned(pin))
            pin.write_text('# comment\n'+':'.join(['AB']*32)+'\n'); self.assertEqual('ab'*32, signing.pinned(pin))
            for bad in ('ab'*31, 'ab'*32+'\n'+'cd'*32):
                pin.write_text(bad)
                with self.assertRaises(signing.Refused): signing.pinned(pin)


if __name__ == '__main__': unittest.main()
