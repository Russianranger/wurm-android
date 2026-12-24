#!/usr/bin/env python3
"""Check that ARM64 libraries load on devices with 16 KB memory pages.

Two rules from https://developer.android.com/guide/practices/page-sizes: every LOAD segment is
aligned to the page size, and the RELRO region ends on a page boundary or with its own segment.
Breaking the second one makes neighbouring writable data read-only, which crashes later.
"""
import argparse
from pathlib import Path
import struct
import sys

PAGE = 16384


def problems(data, page=PAGE):
    """Return why this 64-bit little-endian ELF is unsafe with [page]-byte memory pages."""
    if data[:6] != b'\x7fELF\x02\x01':
        return ['not a 64-bit little-endian ELF file']
    offset, = struct.unpack_from('<Q', data, 32)
    size, count = struct.unpack_from('<HH', data, 54)
    loads, relro, found = [], [], []
    for i in range(count):
        kind, _, file_offset, address, _, _, memory, align = struct.unpack_from('<IIQQQQQQ', data, offset + i * size)
        if kind == 1: loads.append((address, address + memory, file_offset, align))
        if kind == 0x6474e552: relro.append((address, address + memory))
    if not loads: found.append('no LOAD segment')
    for start, _, file_offset, align in loads:
        if align % page or (start - file_offset) % page:
            found.append(f'LOAD segment at {start:#x} is aligned to {align} bytes')
    for start, end in relro:
        owner = next((load for load in loads if load[0] <= start < load[1]), None)
        if end % page and (owner is None or end < owner[1]):
            found.append(f'RELRO ends inside a writable page at {end:#x}')
    return found


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('files', nargs='+', type=Path, help='libraries, or folders searched for *.so')
    parser.add_argument('--page', type=int, default=PAGE)
    args = parser.parse_args()
    files = [f for path in args.files for f in (sorted(path.rglob('*.so')) if path.is_dir() else [path])]
    bad = 0
    for file in files:
        for problem in problems(file.read_bytes(), args.page):
            print(f'{file}: {problem}', file=sys.stderr); bad += 1
    if not files: raise SystemExit('No libraries found')
    if bad: raise SystemExit(f'{bad} problems for {args.page}-byte pages')
    print(f'{len(files)} libraries are safe for {args.page}-byte pages')


if __name__ == '__main__': main()
