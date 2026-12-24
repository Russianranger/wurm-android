#!/usr/bin/env python3
"""Check that ARM64 libraries load on devices with 4 KB as well as 16 KB memory pages.

Every LOAD segment must be aligned to the largest page size. The loader also write-protects RELRO,
rounded outward to the pages of the device it runs on. So for every page size, that range may
neither reach past the library, or it can't be opened at all, nor cover other writable data, or it
crashes later. See https://developer.android.com/guide/practices/page-sizes.
"""
import argparse
from pathlib import Path
import struct
import sys

SIZES = (4096, 16384)  # What Android devices use.
PAGE = SIZES[-1]


def problems(data, page=PAGE):
    """Return why this 64-bit little-endian ELF is unsafe on devices with pages of up to [page] bytes."""
    if data[:6] != b'\x7fELF\x02\x01':
        return ['not a 64-bit little-endian ELF file']
    offset, = struct.unpack_from('<Q', data, 32)
    size, count = struct.unpack_from('<HH', data, 54)
    loads, relro, found = [], [], []
    for i in range(count):
        kind, flags, file_offset, address, _, _, memory, align = struct.unpack_from('<IIQQQQQQ', data, offset + i * size)
        if kind == 1: loads.append((address, address + memory, file_offset, align, flags & 2))
        if kind == 0x6474e552: relro.append((address, address + memory))
    if not loads: return ['no LOAD segment']
    for start, _, file_offset, align, _ in loads:
        if align % page or (start - file_offset) % page:
            found.append(f'LOAD segment at {start:#x} is aligned to {align} bytes')
    for size in (size for size in SIZES if size <= page):
        library_end = -(-max(load[1] for load in loads) // size) * size
        for start, end in relro:
            first, last = start // size * size, -(-end // size) * size
            if last > library_end:
                found.append(f'RELRO reaches {last - library_end} bytes past the library with {size}-byte pages')
            for low, high, _, _, writable in loads:
                if writable and (max(low, first) < min(high, start) or max(low, end) < min(high, last)):
                    found.append(f'RELRO locks other writable data with {size}-byte pages')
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
    if bad: raise SystemExit(f'{bad} problems for memory pages of up to {args.page} bytes')
    print(f'{len(files)} libraries are safe for memory pages of up to {args.page} bytes')


if __name__ == '__main__': main()
