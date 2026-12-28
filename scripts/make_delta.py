#!/usr/bin/env python3
"""Generate an ARCTICDELTA1 binary delta patch between <old> and <new>."""

import gzip
import hashlib
import struct
import sys

MAGIC = b"ARCTICDELTA1\n"
BLOCK = 32


def make_delta(old: bytes, new: bytes) -> bytes:
    # Index non-overlapping BLOCK-byte chunks of `old` (first occurrence wins).
    index: dict[bytes, int] = {}
    n_old = len(old)
    n_new = len(new)
    for off in range(0, n_old - BLOCK + 1, BLOCK):
        chunk = old[off : off + BLOCK]
        if chunk not in index:
            index[chunk] = off

    ops = bytearray()
    lit = bytearray()

    def flush_lit() -> None:
        if lit:
            ops.append(0x02)
            ops.extend(struct.pack("<I", len(lit)))
            ops.extend(lit)
            lit.clear()

    pos = 0
    while pos <= n_new - BLOCK:
        hit = index.get(new[pos : pos + BLOCK])
        if hit is None:
            lit.append(new[pos])
            pos += 1
            continue

        # Extend exact match backwards into pending literals if possible.
        while lit and hit > 0 and old[hit - 1] == lit[-1]:
            lit.pop()
            hit -= 1
            pos -= 1

        # Extend exact match forwards.
        mlen = BLOCK
        while pos + mlen < n_new and hit + mlen < n_old and new[pos + mlen] == old[hit + mlen]:
            mlen += 1

        flush_lit()
        ops.append(0x00)
        ops.extend(struct.pack("<II", hit, mlen))
        pos += mlen

        # Greedily emit short DIFF spans where bytes mostly match (typical of shifted jump targets).
        while pos + 16 < n_new and hit + mlen + 16 < n_old:
            old_pos = hit + mlen
            same = sum(1 for k in range(16) if new[pos + k] == old[old_pos + k])
            if same < 8:
                break
            dlen = 16
            while pos + dlen < n_new and old_pos + dlen < n_old and dlen < 4096:
                if new[pos + dlen] == old[old_pos + dlen]:
                    # Stop if we hit a long exact match run to emit a zero-byte COPY instead.
                    if pos + dlen + BLOCK <= n_new and new[pos + dlen : pos + dlen + BLOCK] == old[old_pos + dlen : old_pos + dlen + BLOCK]:
                        break
                dlen += 1
                if dlen % 16 == 0:
                    recent = sum(1 for k in range(dlen - 16, dlen) if new[pos + k] == old[old_pos + k])
                    if recent < 6:
                        dlen -= 16
                        break
            if dlen == 0:
                break
            diff = bytes((new[pos + k] - old[old_pos + k]) & 0xFF for k in range(dlen))
            ops.append(0x01)
            ops.extend(struct.pack("<II", old_pos, dlen))
            ops.extend(diff)
            pos += dlen
            mlen += dlen

    if pos < n_new:
        lit.extend(new[pos:])
    flush_lit()

    compressed = gzip.compress(bytes(ops), compresslevel=9)
    return MAGIC + struct.pack("<Q", n_new) + compressed


def verify_delta(old: bytes, patch: bytes, expected_sha256: str) -> None:
    assert patch.startswith(MAGIC), "bad magic"
    expected_len = struct.unpack("<Q", patch[len(MAGIC) : len(MAGIC) + 8])[0]
    raw = gzip.decompress(patch[len(MAGIC) + 8 :])
    out = bytearray()
    i = 0
    n = len(raw)
    while i < n:
        op = raw[i]
        i += 1
        if op == 0x00:
            off, length = struct.unpack("<II", raw[i : i + 8])
            i += 8
            out.extend(old[off : off + length])
        elif op == 0x01:
            off, length = struct.unpack("<II", raw[i : i + 8])
            i += 8
            diff = raw[i : i + length]
            i += length
            out.extend((old[off + k] + diff[k]) & 0xFF for k in range(length))
        elif op == 0x02:
            (length,) = struct.unpack("<I", raw[i : i + 4])
            i += 4
            out.extend(raw[i : i + length])
            i += length
        else:
            raise ValueError(f"unknown op {op}")
    assert len(out) == expected_len, f"len {len(out)} != {expected_len}"
    got = hashlib.sha256(out).hexdigest()
    assert got == expected_sha256, f"sha256 {got} != {expected_sha256}"


def main() -> int:
    if len(sys.argv) != 4:
        print("usage: make_delta.py <old> <new> <out.patch>", file=sys.stderr)
        return 2
    old = open(sys.argv[1], "rb").read()
    new = open(sys.argv[2], "rb").read()
    patch = make_delta(old, new)
    verify_delta(old, patch, hashlib.sha256(new).hexdigest())
    with open(sys.argv[3], "wb") as f:
        f.write(patch)
    ratio = (len(patch) * 100.0 / len(new)) if new else 100.0
    print(f"delta: {len(new)} -> {len(patch)} bytes ({ratio:.1f}%)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
