#!/usr/bin/env python3
"""Open every native library of the given APKs with a real loader, with 4 KB and 16 KB memory pages.

Version 0.11.0 passed every static check, but its OpenGL library could not be opened on any phone
with 4 KB pages. Android's own loader can't run in a build, so this uses the Linux one under QEMU,
which maps, relocates and write-protects a library in the same way. Android's system libraries are
replaced by stubs and constructors are switched off, so no code of the libraries runs.

Needs the packages qemu-user and gcc-aarch64-linux-gnu.
"""
import argparse
import importlib.util
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
CROSS = 'aarch64-linux-gnu-'
OPENER = '''#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
int main(int count, char **arguments) {
    if (sysconf(_SC_PAGESIZE) != atol(arguments[1])) { puts("this emulator can't change the page size"); return 2; }
    if (dlopen(arguments[2], RTLD_NOW | RTLD_LOCAL)) return 0;
    puts(dlerror()); return 1;
}
'''


def program_headers(data):
    offset, = struct.unpack_from('<Q', data, 32)
    size, count = struct.unpack_from('<HH', data, 54)
    return [struct.unpack_from('<IIQQQQQQ', data, offset + i * size) for i in range(count)]


def openable(data):
    """The library without constructors and without Android's symbol versions, which Linux lacks."""
    data = bytearray(data)
    for kind, _, offset, _, _, size, _, _ in program_headers(data):
        for entry in range(offset, offset + size, 16) if kind == 2 else ():
            tag, = struct.unpack_from('<q', data, entry)
            if tag in (27, 28): struct.pack_into('<Q', data, entry + 8, 0)  # Sizes of the init and fini arrays.
            if tag in (12, 13, 0x6ffffff0) or 0x6ffffffc <= tag <= 0x6fffffff: struct.pack_into('<q', data, entry, 0x6ffffef0)
    return bytes(data)


def check(apk, opener, pages):
    with zipfile.ZipFile(apk) as archive:
        files = {Path(name).name: archive.read(name) for name in archive.namelist() if name.startswith('lib/arm64-v8a/')}
    if not files: raise SystemExit(f'{apk} has no ARM64 libraries')
    libraries = {name: data for name, data in files.items() if not any(header[0] == 3 for header in program_headers(data))}
    failures = []
    with tempfile.TemporaryDirectory(prefix='wurm-loading-') as folder:
        folder = Path(folder); needed, undefined = {}, set()
        for name, data in libraries.items():
            (folder/name).write_bytes(data)
            table = subprocess.run([CROSS+'readelf', '-W', '-d', '--dyn-syms', folder/name], check=True, capture_output=True, text=True).stdout
            needed[name] = set(re.findall(r'\(NEEDED\).*?\[(.*?)\]', table))
            undefined |= set(re.findall(r' UND ([A-Za-z_]\w*)', table))
            (folder/name).write_bytes(openable(data))
        (folder/'stub.s').write_text('.text\n' + ''.join(f'.weak {name}\n.type {name},%function\n{name}:\n' for name in sorted(undefined)) + ' mov x0, #0\n ret\n')
        for name in set().union(*needed.values()) - set(libraries):
            subprocess.run([CROSS+'gcc', '-shared', '-nostdlib', '-Wl,-z,max-page-size=65536', f'-Wl,-soname,{name}', '-o', folder/name, folder/'stub.s'], check=True)
        for page in pages.SIZES:
            # Which libraries have to support larger pages is decided by the static checks. They can
            # only be opened here if the libraries they need do as well.
            expected = {name for name, data in libraries.items() if page == pages.SIZES[0] or not pages.problems(data, page)}
            while any(needed[name] & set(libraries) - expected for name in expected):
                expected = {name for name in expected if not needed[name] & set(libraries) - expected}
            opened = 0
            for name in sorted(expected):
                result = subprocess.run(['qemu-aarch64', '-p', str(page), '-L', '/usr/aarch64-linux-gnu', '-E', f'LD_LIBRARY_PATH={folder}', opener, str(page), folder/name],
                                        capture_output=True, text=True, timeout=60)
                opened += not result.returncode
                if result.returncode: failures.append(f'{apk.name}: {name} with {page}-byte pages: {(result.stdout or result.stderr).strip()[-300:].replace(str(folder) + "/", "")}')
            print(f'{apk.name}: opened {opened} of {len(expected)} libraries that support {page}-byte memory pages')
    return failures


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apks', nargs='+', type=Path)
    args = parser.parse_args()
    spec = importlib.util.spec_from_file_location('elf_pages', ROOT/'scripts/check-elf-pages.py')
    pages = importlib.util.module_from_spec(spec); spec.loader.exec_module(pages)
    with tempfile.TemporaryDirectory(prefix='wurm-opener-') as folder:
        source, opener = Path(folder)/'open.c', Path(folder)/'open'
        source.write_text(OPENER)
        subprocess.run([CROSS+'gcc', '-O1', '-o', opener, source, '-ldl'], check=True)
        failures = [failure for apk in args.apks for failure in check(apk, opener, pages)]
    for failure in failures: print(f'::error::{failure}')
    if failures: raise SystemExit(1)


if __name__ == '__main__': main()
