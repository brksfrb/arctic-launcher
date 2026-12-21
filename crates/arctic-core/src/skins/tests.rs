use super::*;

/// Encode an RGBA buffer as PNG.
pub(super) fn png(w: u32, h: u32, mut fill: impl FnMut(u32, u32) -> [u8; 4]) -> Vec<u8> {
    let mut data = Vec::with_capacity((w * h * 4) as usize);
    for y in 0..h {
        for x in 0..w {
            data.extend_from_slice(&fill(x, y));
        }
    }
    let mut out = Vec::new();
    let mut enc = png::Encoder::new(&mut out, w, h);
    enc.set_color(png::ColorType::Rgba);
    enc.set_depth(png::BitDepth::Eight);
    let mut writer = enc.write_header().unwrap();
    writer.write_image_data(&data).unwrap();
    drop(writer);
    out
}

#[test]
fn decodes_modern_and_legacy_skins() {
    let modern = decode(&png(64, 64, |_, _| [1, 2, 3, 255])).unwrap();
    assert!(!modern.legacy);
    assert_eq!(modern.pixel(10, 10), [1, 2, 3, 255]);

    // Legacy: right leg at (0,16) is copied to the left leg slot (16,48).
    let legacy = decode(&png(64, 32, |x, y| {
        if (0..16).contains(&x) && (16..32).contains(&y) {
            [9, 9, 9, 255]
        } else {
            [0, 0, 0, 0]
        }
    }))
    .unwrap();
    assert!(legacy.legacy);
    assert_eq!(legacy.pixel(20, 52), [9, 9, 9, 255]);
}

#[test]
fn rejects_wrong_sizes() {
    assert!(decode(&png(32, 32, |_, _| [0; 4])).is_err());
    assert!(decode(&png(32, 16, |_, _| [0; 4])).is_err());
    assert!(decode(&png(1024, 1024, |_, _| [0; 4])).is_err());
    assert!(decode(&png(96, 96, |_, _| [0; 4])).is_err());
    assert!(decode(&png(128, 96, |_, _| [0; 4])).is_err());
    assert!(decode(&png(64, 48, |_, _| [0; 4])).is_err());
    assert!(decode(&png(128, 32, |_, _| [0; 4])).is_err());
    assert!(decode(&png(64, 128, |_, _| [0; 4])).is_err());
    assert!(decode(b"not a png").is_err());
    assert!(decode(&[]).is_err());
}

#[test]
fn accepts_every_skin_size() {
    for (w, h) in [
        (64, 64),
        (64, 32),
        (128, 128),
        (128, 64),
        (256, 256),
        (256, 128),
        (512, 512),
        (512, 256),
    ] {
        let skin =
            decode(&png(w, h, |_, _| [1, 2, 3, 255])).unwrap_or_else(|e| panic!("{w}x{h}: {e}"));
        assert_eq!(skin.source_width, w);
        assert_eq!(skin.legacy, h * 2 == w, "{w}x{h}");
        assert_eq!(skin.is_hd(), w > 64);
        assert_eq!(skin.rgba.len(), 64 * 64 * 4);
        assert_eq!(skin.pixel(10, 10), [1, 2, 3, 255]);
        assert!(is_skin_size(w, h));
    }
}

#[test]
fn hd_skin_is_sampled_to_the_64_layout() {
    // Each 64-grid cell is a 4×4 block at 256 wide with its own color.
    let skin = decode(&png(256, 256, |x, y| {
        [(x / 4) as u8, (y / 4) as u8, 7, 255]
    }))
    .unwrap();
    assert_eq!(skin.pixel(10, 20), [10, 20, 7, 255]);
    assert_eq!(skin.pixel(63, 63), [63, 63, 7, 255]);
    // Legacy HD expands the limbs like 64×32.
    let legacy = decode(&png(128, 64, |x, y| {
        if x < 32 && (32..64).contains(&y) {
            [9, 9, 9, 255]
        } else {
            [0; 4]
        }
    }))
    .unwrap();
    assert!(legacy.legacy);
    assert_eq!(legacy.pixel(20, 52), [9, 9, 9, 255]);
}

#[test]
fn guesses_slim_arms_on_hd_skins() {
    for w in [64u32, 128, 256, 512] {
        let s = w / 64;
        let classic = decode(&png(w, w, |_, _| [5, 5, 5, 255])).unwrap();
        assert_eq!(classic.guess_variant(), Variant::Classic, "{w}");
        let slim = decode(&png(w, w, |x, y| {
            if (54 * s..56 * s).contains(&x) && (16 * s..32 * s).contains(&y) {
                [0; 4]
            } else {
                [5, 5, 5, 255]
            }
        }))
        .unwrap();
        assert_eq!(slim.guess_variant(), Variant::Slim, "{w}");
        // One opaque pixel inside the checked block means classic.
        let mostly = decode(&png(w, w, |x, y| {
            if (x, y) == (54 * s, 20 * s) {
                [5, 5, 5, 255]
            } else if (54 * s..56 * s).contains(&x) && (16 * s..32 * s).contains(&y) {
                [0; 4]
            } else {
                [5, 5, 5, 255]
            }
        }))
        .unwrap();
        if w > 64 {
            assert_eq!(mostly.guess_variant(), Variant::Classic, "{w}");
        }
        // Legacy never guesses slim.
        let legacy = decode(&png(w, w / 2, |_, _| [0; 4])).unwrap();
        assert_eq!(legacy.guess_variant(), Variant::Classic);
    }
}

#[test]
fn byte_cap_is_one_mib() {
    assert_eq!(MAX_SKIN_BYTES, 1024 * 1024);
    let ok = png(64, 64, |_, _| [1, 1, 1, 255]);
    // Same file padded past the cap after the IEND chunk is rejected on size alone.
    let mut big = ok.clone();
    big.resize(MAX_SKIN_BYTES + 1, 0);
    assert!(decode(&big).is_err());
    let mut exact = ok;
    exact.resize(MAX_SKIN_BYTES, 0);
    assert!(decode(&exact).is_ok());
}

#[test]
fn big_noisy_hd_skin_fits_the_cap() {
    // Incompressible 512×512 is ~1 MiB raw RGBA; it must still pass or fail on size only.
    let mut seed = 0x1234_5678u32;
    let bytes = png(512, 512, |_, _| {
        seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
        let b = seed.to_be_bytes();
        [b[0], b[1], b[2], 255]
    });
    assert_eq!(decode(&bytes).is_ok(), bytes.len() <= MAX_SKIN_BYTES);
}

#[test]
fn hd_header_bomb_is_rejected_from_the_header() {
    let mut huge = png(512, 512, |_, _| [0; 4]);
    huge[16..20].copy_from_slice(&u32::MAX.to_be_bytes());
    huge[20..24].copy_from_slice(&u32::MAX.to_be_bytes());
    assert!(decode(&huge).is_err());
}

#[test]
fn hd_skins_with_different_detail_are_not_the_same() {
    let dir = tempfile::tempdir().unwrap();
    let mut lib = Library::default();
    // Identical at 64×64 sampling, different at full resolution.
    let a = png(128, 128, |_, _| [5, 5, 5, 255]);
    let b = png(128, 128, |x, y| {
        if (x, y) == (0, 0) {
            [6, 6, 6, 255]
        } else {
            [5, 5, 5, 255]
        }
    });
    let first = lib.add(dir.path(), "A", &a, None).unwrap();
    let second = lib.add(dir.path(), "B", &b, None).unwrap();
    assert_ne!(first.id, second.id);
    assert_eq!(lib.skins.len(), 2);
    // The same HD file is still found again.
    assert_eq!(lib.add(dir.path(), "A2", &a, None).unwrap().id, first.id);
    assert_eq!(lib.dedupe(dir.path()).unwrap(), 0);
}

#[test]
fn library_keeps_original_hd_bytes() {
    let dir = tempfile::tempdir().unwrap();
    let mut lib = Library::default();
    let bytes = png(256, 256, |x, y| [x as u8, y as u8, 1, 255]);
    let entry = lib.add(dir.path(), "HD", &bytes, None).unwrap();
    assert_eq!(Library::read_png(dir.path(), &entry.id).unwrap(), bytes);
    // The game's picker gets the same bytes.
    let json: serde_json::Value =
        serde_json::from_str(&Library::for_game(dir.path()).unwrap()).unwrap();
    use base64::Engine as _;
    let sent = base64::engine::general_purpose::STANDARD
        .decode(json[0]["png"].as_str().unwrap())
        .unwrap();
    assert_eq!(sent, bytes);
}

#[test]
fn refuses_damaged_or_oversized_files_without_allocating() {
    // A tiny file claiming 60000×60000 must fail on the header alone.
    let mut huge = png(64, 64, |_, _| [0; 4]);
    huge[16..20].copy_from_slice(&60_000u32.to_be_bytes());
    huge[20..24].copy_from_slice(&60_000u32.to_be_bytes());
    assert!(decode(&huge).is_err());
    // Image data cut short.
    let mut cut = png(64, 64, |_, _| [9, 9, 9, 255]);
    cut.truncate(cut.len() / 2);
    assert!(decode(&cut).is_err());
}

#[test]
fn guesses_slim_arms() {
    let classic = decode(&png(64, 64, |_, _| [5, 5, 5, 255])).unwrap();
    assert_eq!(classic.guess_variant(), Variant::Classic);
    let slim = decode(&png(64, 64, |x, y| {
        if (54..56).contains(&x) && (16..32).contains(&y) {
            [0, 0, 0, 0]
        } else {
            [5, 5, 5, 255]
        }
    }))
    .unwrap();
    assert_eq!(slim.guess_variant(), Variant::Slim);
}

#[test]
fn library_add_update_remove() {
    let dir = tempfile::tempdir().unwrap();
    let mut lib = Library::default();
    let bytes = png(64, 64, |_, _| [5, 5, 5, 255]);
    let entry = lib.add(dir.path(), "  Mine  ", &bytes, None).unwrap();
    assert_eq!(entry.name, "Mine");
    assert_eq!(entry.variant, Variant::Classic);
    assert_eq!(Library::read_png(dir.path(), &entry.id).unwrap(), bytes);

    lib.update(dir.path(), &entry.id, |e| e.variant = Variant::Slim)
        .unwrap();
    let loaded = Library::load(dir.path()).unwrap();
    assert_eq!(loaded.skins[0].variant, Variant::Slim);

    lib.remove(dir.path(), &entry.id).unwrap();
    assert!(Library::load(dir.path()).unwrap().skins.is_empty());
    assert!(!Library::png_path(dir.path(), &entry.id).exists());
}

#[test]
fn adding_the_same_skin_twice_keeps_one() {
    let dir = tempfile::tempdir().unwrap();
    let mut lib = Library::default();
    let bytes = png(64, 64, |x, _| [x as u8, 5, 5, 255]);
    let first = lib.add(dir.path(), "One", &bytes, None).unwrap();
    assert_eq!(
        lib.find_same(dir.path(), &bytes).map(|e| e.id.as_str()),
        Some(first.id.as_str())
    );
    let again = lib.add(dir.path(), "Two", &bytes, None).unwrap();
    assert_eq!(again.id, first.id);
    assert_eq!(lib.skins.len(), 1);
    let other = png(64, 64, |_, _| [9, 9, 9, 255]);
    lib.add(dir.path(), "Other", &other, None).unwrap();
    assert_eq!(lib.skins.len(), 2);
}

#[test]
fn dedupe_removes_copies_made_before_adding_checked() {
    let dir = tempfile::tempdir().unwrap();
    let bytes = png(64, 64, |x, _| [x as u8, 5, 5, 255]);
    let other = png(64, 64, |_, _| [9, 9, 9, 255]);
    // Three copies of one skin and one other, as older versions could leave.
    let mut lib = Library::default();
    for (i, b) in [&bytes, &other, &bytes, &bytes].iter().enumerate() {
        let id = format!("s{i}");
        std::fs::write(Library::png_path(dir.path(), &id), b).unwrap();
        lib.skins.push(SkinEntry {
            id,
            name: "x".into(),
            variant: Variant::Classic,
            added: 0,
        });
    }
    assert_eq!(lib.dedupe(dir.path()).unwrap(), 2);
    let ids: Vec<&str> = lib.skins.iter().map(|s| s.id.as_str()).collect();
    assert_eq!(ids, ["s0", "s1"]);
    assert!(!Library::png_path(dir.path(), "s2").exists());
    assert_eq!(Library::load(dir.path()).unwrap().skins.len(), 2);
    assert_eq!(lib.dedupe(dir.path()).unwrap(), 0);
}

#[test]
fn invalid_files_are_not_added() {
    let dir = tempfile::tempdir().unwrap();
    let mut lib = Library::default();
    assert!(lib.add(dir.path(), "x", b"nope", None).is_err());
    assert!(lib.skins.is_empty());
}

#[test]
fn opaque_legacy_hat_is_cleared() {
    let skin = decode(&png(64, 32, |_, _| [0, 0, 0, 255])).unwrap();
    assert_eq!(skin.pixel(40, 8)[3], 0);
    assert_eq!(skin.pixel(8, 8)[3], 255);
    // A hat with any transparency is kept.
    let kept = decode(&png(64, 32, |x, y| {
        if x == 63 && y == 0 {
            [0; 4]
        } else {
            [1, 1, 1, 255]
        }
    }))
    .unwrap();
    assert_eq!(kept.pixel(40, 8)[3], 255);
}

#[test]
fn mojang_upload_refuses_hd_skins_before_any_request() {
    let hd = png(128, 128, |_, _| [1, 2, 3, 255]);
    let err = api::upload_skin("token", Variant::Classic, &hd).unwrap_err();
    assert!(err.to_string().contains("64×64"), "{err}");
}

/// A PNG with the IHDR size patched (and its CRC recomputed), so the header claims `w`×`h`.
fn png_with_header_size(w: u32, h: u32) -> Vec<u8> {
    let mut data = png(64, 64, |_, _| [0; 4]);
    data[16..20].copy_from_slice(&w.to_be_bytes());
    data[20..24].copy_from_slice(&h.to_be_bytes());
    let mut crc = u32::MAX;
    for &b in &data[12..29] {
        crc ^= u32::from(b);
        for _ in 0..8 {
            crc = if crc & 1 == 1 {
                (crc >> 1) ^ 0xEDB8_8320
            } else {
                crc >> 1
            };
        }
    }
    data[29..33].copy_from_slice(&(!crc).to_be_bytes());
    data
}

#[test]
fn header_heights_that_wrap_when_doubled_are_refused() {
    for (w, h) in [(512, 0x8000_0100), (64, 0x8000_0020)] {
        assert!(!is_skin_size(w, h), "{w}x{h}");
        assert!(decode(&png_with_header_size(w, h)).is_err(), "{w}x{h}");
    }
}
