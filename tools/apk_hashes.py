#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-or-later
"""Prints the SHA-256 of an APK and of every file in it, or compares two APKs.

apk_hashes.py A.apk          all hashes
apk_hashes.py A.apk B.apk    only what differs; exit code 1 if anything does
"""
import hashlib
import sys
import zipfile


def entries(path):
    with zipfile.ZipFile(path) as z:
        return {i.filename: hashlib.sha256(z.read(i)).hexdigest() for i in z.infolist()}


def whole(path):
    with open(path, "rb") as f:
        return hashlib.sha256(f.read()).hexdigest()


if len(sys.argv) == 2:
    print(whole(sys.argv[1]), " (whole file)")
    for name, digest in sorted(entries(sys.argv[1]).items()):
        print(digest, "", name)
elif len(sys.argv) == 3:
    a, b = sys.argv[1:]
    if whole(a) == whole(b):
        print("identical:", whole(a))
        sys.exit(0)
    ea, eb = entries(a), entries(b)
    names = [n for n in sorted(ea.keys() | eb.keys()) if ea.get(n) != eb.get(n)]
    for n in names:
        print("only in", b if n not in ea else a if n not in eb else "both, different", ":", n)
    if not names:
        print("all files are the same; only the ZIP structure or the signature differs")
    sys.exit(1)
else:
    sys.exit(__doc__)
