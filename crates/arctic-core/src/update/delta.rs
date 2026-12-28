//! Pure-Rust binary delta patcher (`ARCTICDELTA1`) using `flate2` gzip compression.
//!
//! Format:
//! - 13-byte magic: `b"ARCTICDELTA1\n"`
//! - 8-byte little-endian `u64`: expected output length
//! - gzip stream of opcodes:
//!   - `0x00` + `old_off: u32 (LE)` + `len: u32 (LE)`: copy `old[old_off..old_off+len]`
//!   - `0x01` + `old_off: u32 (LE)` + `len: u32 (LE)` + `diff[len]`: `old[old_off+i].wrapping_add(diff[i])`
//!   - `0x02` + `len: u32 (LE)` + `raw[len]`: literal insert

use std::io::{self, Cursor, Read};

use flate2::read::GzDecoder;

pub const MAGIC: &[u8] = b"ARCTICDELTA1\n";
const MAX_OUTPUT_BYTES: usize = 256 * 1024 * 1024;

pub fn apply(old: &[u8], patch: &[u8]) -> io::Result<Vec<u8>> {
    let rest = patch
        .strip_prefix(MAGIC)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "invalid delta patch magic"))?;
    if rest.len() < 8 {
        return Err(io::Error::new(
            io::ErrorKind::UnexpectedEof,
            "truncated delta header",
        ));
    }
    let expected_len = u64::from_le_bytes(rest[..8].try_into().unwrap()) as usize;
    if expected_len > MAX_OUTPUT_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "delta output exceeds size limit",
        ));
    }
    let mut dec = GzDecoder::new(Cursor::new(&rest[8..]));
    let mut out = Vec::with_capacity(expected_len);
    let mut op = [0u8; 1];
    let mut diff_buf = Vec::new();
    while dec.read(&mut op)? == 1 {
        match op[0] {
            0x00 => {
                let off = read_u32(&mut dec)? as usize;
                let len = read_u32(&mut dec)? as usize;
                let end = off
                    .checked_add(len)
                    .filter(|&e| e <= old.len())
                    .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "copy out of bounds"))?;
                if out.len().saturating_add(len) > expected_len {
                    return Err(io::Error::new(io::ErrorKind::InvalidData, "output overflow"));
                }
                out.extend_from_slice(&old[off..end]);
            }
            0x01 => {
                let off = read_u32(&mut dec)? as usize;
                let len = read_u32(&mut dec)? as usize;
                let end = off
                    .checked_add(len)
                    .filter(|&e| e <= old.len())
                    .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "diff out of bounds"))?;
                if out.len().saturating_add(len) > expected_len {
                    return Err(io::Error::new(io::ErrorKind::InvalidData, "output overflow"));
                }
                diff_buf.resize(len, 0);
                dec.read_exact(&mut diff_buf)?;
                for (&base, &d) in old[off..end].iter().zip(diff_buf.iter()) {
                    out.push(base.wrapping_add(d));
                }
            }
            0x02 => {
                let len = read_u32(&mut dec)? as usize;
                if out.len().saturating_add(len) > expected_len {
                    return Err(io::Error::new(io::ErrorKind::InvalidData, "output overflow"));
                }
                let start = out.len();
                out.resize(start + len, 0);
                dec.read_exact(&mut out[start..])?;
            }
            other => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("unknown delta opcode {other}"),
                ));
            }
        }
    }
    if out.len() != expected_len {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("delta length mismatch: got {}, expected {expected_len}", out.len()),
        ));
    }
    Ok(out)
}

fn read_u32(r: &mut impl Read) -> io::Result<u32> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b)?;
    Ok(u32::from_le_bytes(b))
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::Compression;
    use flate2::write::GzEncoder;
    use std::io::Write;

    #[test]
    fn roundtrip_copy_diff_insert() {
        let old = b"Hello Arctic Launcher v0.7.12 binary payload!";
        let mut ops = Vec::new();
        // COPY "Hello Arctic Launcher v0.7." (0..27)
        ops.push(0x00);
        ops.extend_from_slice(&0u32.to_le_bytes());
        ops.extend_from_slice(&27u32.to_le_bytes());
        // DIFF "12" -> "13" (27..29)
        ops.push(0x01);
        ops.extend_from_slice(&27u32.to_le_bytes());
        ops.extend_from_slice(&2u32.to_le_bytes());
        ops.extend_from_slice(&[0u8, 1u8]);
        // INSERT "!"
        ops.push(0x02);
        ops.extend_from_slice(&1u32.to_le_bytes());
        ops.push(b'!');

        let mut gz = GzEncoder::new(Vec::new(), Compression::default());
        gz.write_all(&ops).unwrap();
        let compressed = gz.finish().unwrap();

        let mut patch = Vec::from(MAGIC);
        patch.extend_from_slice(&30u64.to_le_bytes());
        patch.extend_from_slice(&compressed);

        let result = apply(old, &patch).unwrap();
        assert_eq!(result, b"Hello Arctic Launcher v0.7.13!");
    }

    #[test]
    fn rejects_bad_magic() {
        assert!(apply(b"abc", b"NOTDELTA").is_err());
    }
}
