#!/usr/bin/env python3
"""Fails if a 64-bit native library in an APK is not aligned for 16 KB memory pages.

Also looks inside Chaquopy's .imy archives (Python packages with C extensions) and warns about those.
"""
import io
import struct
import sys
import zipfile


def min_load_align(data):
    if data[:4] != b"\x7fELF" or data[4] != 2:        # 64-bit ELF only
        return None
    phoff, = struct.unpack_from("<Q", data, 32)
    size, count = struct.unpack_from("<HH", data, 54)
    aligns = []
    for i in range(count):
        base = phoff + i * size
        if struct.unpack_from("<I", data, base)[0] == 1:   # PT_LOAD
            aligns.append(struct.unpack_from("<Q", data, base + 48)[0])
    return min(aligns) if aligns else None


def scan(archive, prefix, bad):
    for name in archive.namelist():
        if name.endswith(".so"):
            align = min_load_align(archive.read(name))
            if align is not None and align < 16384:
                bad.append((prefix + name, align))
        elif name.endswith(".imy"):
            with zipfile.ZipFile(io.BytesIO(archive.read(name))) as inner:
                scan(inner, prefix + name + "!", bad)


failed = False
for path in sys.argv[1:]:
    bad = []
    with zipfile.ZipFile(path) as apk:
        scan(apk, "", bad)
    for name, align in bad:
        nested = "!" in name
        failed |= not nested
        print(f"{'WARNING' if nested else 'ERROR'}: {name} aligned to {align}, needs 16384")
    print(f"{path}: {len(bad)} unaligned libraries")
sys.exit(1 if failed else 0)
