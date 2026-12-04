#!/usr/bin/env python3
"""Check that the committed Arctic Client pack is what the current mod source builds.

Usage: check_pack.py COMMITTED FRESH [--require JAR_SUFFIX:TEXT ...]

The launcher embeds mod/dist/arctic-client.pack at compile time, so a pack that was not rebuilt
after a client change ships the old client (0.6.14 did). FRESH is a pack built by
`python3 mod/build.py` from the same tree. The two are compared by content (every jar's files,
by SHA-256; manifests are ignored because they carry build-host details), not by bytes, so LZMA or
zip metadata differences never fail the check.

`--require ArcticAgent.class:canSeeReplay` additionally fails if any packed jar holding a file
that ends in the first part lacks the text in it.
"""
import hashlib
import json
import lzma
import struct
import sys

MAGIC = b"ARCTICPACK1\n"
IGNORED = {"META-INF/MANIFEST.MF"}


def load(path):
    raw = lzma.LZMADecompressor(format=lzma.FORMAT_ALONE).decompress(open(path, "rb").read())
    if not raw.startswith(MAGIC):
        sys.exit(f"{path}: not an Arctic pack")
    n = struct.unpack("<I", raw[len(MAGIC):len(MAGIC) + 4])[0]
    index = json.loads(raw[len(MAGIC) + 4:len(MAGIC) + 4 + n])
    at = len(MAGIC) + 4 + n
    spans = []
    for size in index["sizes"]:
        spans.append((at, size))
        at += size
    jars = {}
    for build, entries in index["jars"].items():
        files = {}
        for name, number in entries:
            if number is None or number < 0:
                files[name] = None  # a folder
            else:
                start, size = spans[number]
                files[name] = raw[start:start + size]
        jars[build] = files
    return jars


def digest(files):
    return {n: (None if d is None else hashlib.sha256(d).hexdigest()) for n, d in files.items() if n not in IGNORED}


def main(argv):
    required = []
    args = []
    it = iter(argv)
    for a in it:
        if a == "--require":
            suffix, _, text = next(it).partition(":")
            required.append((suffix, text.encode()))
        else:
            args.append(a)
    if len(args) != 2:
        sys.exit(__doc__)
    committed, fresh = load(args[0]), load(args[1])
    problems = []
    for build in sorted(set(committed) | set(fresh)):
        if build not in committed:
            problems.append(f"{build}: built from source but missing in the committed pack")
        elif build not in fresh:
            problems.append(f"{build}: in the committed pack but no longer built")
        else:
            a, b = digest(committed[build]), digest(fresh[build])
            changed = sorted(n for n in a.keys() | b.keys() if a.get(n) != b.get(n))
            if changed:
                shown = ", ".join(changed[:5]) + (" ..." if len(changed) > 5 else "")
                problems.append(f"{build}: {len(changed)} file(s) differ ({shown})")
    for label, jars in (("committed", committed), ("fresh", fresh)):
        for suffix, text in required:
            for build, files in sorted(jars.items()):
                for name, data in files.items():
                    if name.endswith(suffix) and data is not None and text not in data:
                        problems.append(f"{label} {build}: {name} lacks {text.decode()!r}")
    if problems:
        print("The committed mod/dist/arctic-client.pack is stale. Rebuild it (python3 mod/build.py) and commit it:")
        for p in problems:
            print(f"  - {p}")
        return 1
    print(f"pack is current ({len(committed)} jars)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
