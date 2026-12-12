//! Vanilla-exact cube map panorama renderer (CPU, per-pixel ray cast).
//!
//! Reproduces `CubeMap.render` / `PanoramaRenderer.render` of Minecraft 1.21.1:
//! projection = perspective(85 deg vertical FOV, aspect, 0.05, 10),
//! modelview = RotX(PI) * Translate(blur offset) * RotX(pitch) * RotY(yaw).
//! Instead of rasterising the six quads we invert that transform per pixel,
//! cast the ray into the [-1,1]^3 cube and map the hit to each face's UV.

/// Vertical field of view used by vanilla's CubeMap (radians, 85 degrees).
pub const FOV_Y: f64 = 1.483_529_8;
/// Vanilla title screen pitch (degrees).
pub const VANILLA_PITCH: f64 = 10.0;
/// Vanilla spin rate: `spin += deltaTicks * panoramaSpeed * 0.1` per tick, 20 ticks/s.
pub const VANILLA_DPS: f64 = 0.1 * 20.0;

/// Spin speed with the two linked representations.
pub fn dps_to_secs_per_rotation(dps: f64) -> f64 {
    360.0 / dps
}
pub fn secs_per_rotation_to_dps(secs: f64) -> f64 {
    360.0 / secs
}

/// Vanilla spin (degrees, wrapped to [0,360)) after `t` seconds at `dps`.
pub fn spin_at(t: f64, dps: f64) -> f64 {
    (t * dps).rem_euclid(360.0)
}

/// One panorama face (RGB8).
#[derive(Clone)]
pub struct Face {
    pub w: usize,
    pub h: usize,
    pub rgb: Vec<u8>,
}

impl Face {
    pub fn from_image(img: &image::DynamicImage) -> Self {
        let rgb = img.to_rgb8();
        Self {
            w: rgb.width() as usize,
            h: rgb.height() as usize,
            rgb: rgb.into_raw(),
        }
    }

    /// Bilinear sample with clamp-to-edge; u,v in [0,1], v=0 is the top PNG row.
    fn sample(&self, u: f64, v: f64) -> [f32; 3] {
        let x = u * self.w as f64 - 0.5;
        let y = v * self.h as f64 - 0.5;
        let x0 = x.floor();
        let y0 = y.floor();
        let fx = (x - x0) as f32;
        let fy = (y - y0) as f32;
        let cx = |i: f64| (i.max(0.0) as usize).min(self.w - 1);
        let cy = |i: f64| (i.max(0.0) as usize).min(self.h - 1);
        let (xa, xb, ya, yb) = (cx(x0), cx(x0 + 1.0), cy(y0), cy(y0 + 1.0));
        let px = |xx: usize, yy: usize| {
            let i = (yy * self.w + xx) * 3;
            [
                self.rgb[i] as f32,
                self.rgb[i + 1] as f32,
                self.rgb[i + 2] as f32,
            ]
        };
        let (p00, p10, p01, p11) = (px(xa, ya), px(xb, ya), px(xa, yb), px(xb, yb));
        let mut out = [0.0; 3];
        for c in 0..3 {
            let top = p00[c] + (p10[c] - p00[c]) * fx;
            let bot = p01[c] + (p11[c] - p01[c]) * fx;
            out[c] = top + (bot - top) * fy;
        }
        out
    }
}

/// Six faces in vanilla order: front, right, back, left, up, down.
#[derive(Clone)]
pub struct CubeMap {
    pub faces: [Face; 6],
}

type V3 = [f64; 3];

fn rot_x(a: f64) -> [V3; 3] {
    let (s, c) = a.sin_cos();
    [[1.0, 0.0, 0.0], [0.0, c, -s], [0.0, s, c]]
}
fn rot_y(a: f64) -> [V3; 3] {
    let (s, c) = a.sin_cos();
    [[c, 0.0, s], [0.0, 1.0, 0.0], [-s, 0.0, c]]
}
fn transpose_mv(m: &[V3; 3], v: V3) -> V3 {
    [
        m[0][0] * v[0] + m[1][0] * v[1] + m[2][0] * v[2],
        m[0][1] * v[0] + m[1][1] * v[1] + m[2][1] * v[2],
        m[0][2] * v[0] + m[1][2] * v[1] + m[2][2] * v[2],
    ]
}

/// Face index and UV for a point `p` on the surface of the cube (vanilla vertex layout).
/// `axis`/`positive` tell which cube plane was hit.
pub fn face_uv(axis: usize, positive: bool, p: V3) -> (usize, f64, f64) {
    let (x, y, z) = (p[0], p[1], p[2]);
    let (face, u, v) = match (axis, positive) {
        (2, true) => (0, (x + 1.0) / 2.0, (y + 1.0) / 2.0),
        (0, true) => (1, (1.0 - z) / 2.0, (y + 1.0) / 2.0),
        (2, false) => (2, (1.0 - x) / 2.0, (y + 1.0) / 2.0),
        (0, false) => (3, (z + 1.0) / 2.0, (y + 1.0) / 2.0),
        (1, false) => (4, (x + 1.0) / 2.0, (z + 1.0) / 2.0),
        _ => (5, (x + 1.0) / 2.0, (1.0 - z) / 2.0),
    };
    (face, u.clamp(0.0, 1.0), v.clamp(0.0, 1.0))
}

/// Which face and UV a ray `o + s*dir` leaving the inside of the cube hits.
pub fn cast(o: V3, dir: V3) -> (usize, f64, f64) {
    let mut best = f64::INFINITY;
    let mut axis = 2;
    let mut positive = true;
    for a in 0..3 {
        if dir[a].abs() < 1e-15 {
            continue;
        }
        let sign = dir[a].signum();
        let s = (sign - o[a]) / dir[a];
        if s < best {
            best = s;
            axis = a;
            positive = sign > 0.0;
        }
    }
    let p = [
        o[0] + best * dir[0],
        o[1] + best * dir[1],
        o[2] + best * dir[2],
    ];
    face_uv(axis, positive, p)
}

/// Vanilla blur pass offsets (note the Java int division in `j % 2 / 2.0F`, `j / 2 / 2.0F`).
pub fn blur_offset(j: usize) -> (f64, f64) {
    let k = ((j % 2) as f64 / 2.0 - 0.5) / 256.0;
    let l = ((j / 2) as f64 / 2.0 - 0.5) / 256.0;
    (k, l)
}

/// Vanilla vertex alpha for pass `j` at fade 1.0: `round(255*h) / (j+1)` (int division).
pub fn blur_alpha(j: usize) -> f32 {
    (255 / (j as i32 + 1)) as f32 / 255.0
}

impl CubeMap {
    /// Render one frame as RGB8. `pitch`/`yaw` in degrees (vanilla: pitch 10, yaw = -spin).
    pub fn render(&self, w: usize, h: usize, pitch: f64, yaw: f64, blur: bool) -> Vec<u8> {
        let passes = if blur { 4 } else { 1 };
        let mut out = vec![0u8; w * h * 3];
        let rx = rot_x(pitch.to_radians());
        let ry = rot_y(yaw.to_radians());
        let th = (FOV_Y / 2.0).tan();
        let aspect = w as f64 / h as f64;
        crate::par_chunks(&mut out, w * 3, |py, row| {
            let ndc_y = 1.0 - (py as f64 + 0.5) / h as f64 * 2.0;
            for px in 0..w {
                let ndc_x = (px as f64 + 0.5) / w as f64 * 2.0 - 1.0;
                // view-space ray (camera looks down -Z), then undo RotX(PI) = diag(1,-1,-1)
                let d = [ndc_x * th * aspect, -(ndc_y * th), 1.0];
                let mut acc = [0.0f32; 3];
                for j in 0..passes {
                    let (k, l) = if blur { blur_offset(j) } else { (0.0, 0.0) };
                    // v = (Rx*Ry)^T (A^-1 p - t) = Ry^T Rx^T (...)
                    let t = [k, l, 0.0];
                    let dir = transpose_mv(&ry, transpose_mv(&rx, d));
                    let o = transpose_mv(&ry, transpose_mv(&rx, [-t[0], -t[1], -t[2]]));
                    let (f, u, v) = cast(o, dir);
                    let s = self.faces[f].sample(u, v);
                    if j == 0 {
                        acc = s;
                    } else {
                        let a = blur_alpha(j);
                        for c in 0..3 {
                            acc[c] = (s[c] * a + acc[c] * (1.0 - a)).round();
                        }
                    }
                }
                let i = px * 3;
                for c in 0..3 {
                    row[i + c] = acc[c].round().clamp(0.0, 255.0) as u8;
                }
            }
        });
        out
    }

    /// Render the vanilla title screen at spin `spin_deg` (degrees).
    pub fn render_spin(&self, w: usize, h: usize, spin_deg: f64, blur: bool) -> Vec<u8> {
        self.render(w, h, VANILLA_PITCH, -spin_deg, blur)
    }
}

fn normalize_separators(path: &str, separator: &str) -> String {
    path.replace(['/', '\\'], separator)
}

pub fn normalize_dir(dir: &std::path::Path) -> std::path::PathBuf {
    dir.to_str().map_or_else(
        || dir.to_path_buf(),
        |path| normalize_separators(path, std::path::MAIN_SEPARATOR_STR).into(),
    )
}

/// Load `panorama_0..5.png` from a directory.
pub fn load_dir(dir: &std::path::Path) -> crate::Result<CubeMap> {
    let dir = normalize_dir(dir);
    let paths: Vec<std::path::PathBuf> = (0..6).map(|i| dir.join(crate::face_file(i))).collect();
    load_paths(&paths)
}

pub fn load_paths(paths: &[std::path::PathBuf]) -> crate::Result<CubeMap> {
    let mut faces = Vec::new();
    for p in paths {
        let img = image::open(p).map_err(|e| crate::Error(format!("{}: {e}", p.display())))?;
        faces.push(Face::from_image(&img));
    }
    let faces: [Face; 6] = faces
        .try_into()
        .map_err(|_| crate::Error("a panorama needs 6 faces".into()))?;
    Ok(CubeMap { faces })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_mixed_windows_separators() {
        let mixed = r"C:\Users\x\a\screenshots/panoramas\2026-12-10_14.59.33";
        assert_eq!(
            normalize_separators(mixed, "\\"),
            r"C:\Users\x\a\screenshots\panoramas\2026-12-10_14.59.33"
        );
        assert_eq!(
            normalize_separators(mixed, "/"),
            "C:/Users/x/a/screenshots/panoramas/2026-12-10_14.59.33"
        );
    }

    fn solid(c: u8) -> Face {
        Face {
            w: 2,
            h: 2,
            rgb: vec![c; 12],
        }
    }

    #[test]
    fn speed_conversion() {
        assert_eq!(VANILLA_DPS, 2.0);
        assert_eq!(dps_to_secs_per_rotation(2.0), 180.0);
        assert_eq!(secs_per_rotation_to_dps(180.0), 2.0);
        assert!((spin_at(45.0, 2.0) - 90.0).abs() < 1e-12);
        assert!(spin_at(180.0, 2.0).abs() < 1e-12);
    }

    #[test]
    fn face_selection() {
        assert_eq!(cast([0.0; 3], [0.1, 0.0, 1.0]).0, 0);
        assert_eq!(cast([0.0; 3], [1.0, 0.1, 0.0]).0, 1);
        assert_eq!(cast([0.0; 3], [0.0, 0.1, -1.0]).0, 2);
        assert_eq!(cast([0.0; 3], [-1.0, 0.0, 0.1]).0, 3);
        assert_eq!(cast([0.0; 3], [0.0, -1.0, 0.1]).0, 4);
        assert_eq!(cast([0.0; 3], [0.0, 1.0, 0.1]).0, 5);
    }

    #[test]
    fn uv_mapping_matches_vertex_layout() {
        // vertex (-1,-1,1) of face 0 has uv (0,0); (1,1,1) has (1,1)
        assert_eq!(face_uv(2, true, [-1.0, -1.0, 1.0]), (0, 0.0, 0.0));
        assert_eq!(face_uv(2, true, [1.0, 1.0, 1.0]), (0, 1.0, 1.0));
        // face 1: (1,-1,1)->(0,0), (1,-1,-1)->(1,0)
        assert_eq!(face_uv(0, true, [1.0, -1.0, 1.0]), (1, 0.0, 0.0));
        assert_eq!(face_uv(0, true, [1.0, -1.0, -1.0]), (1, 1.0, 0.0));
        // face 2: (1,-1,-1)->(0,0), (-1,1,-1)->(1,1)
        assert_eq!(face_uv(2, false, [1.0, -1.0, -1.0]), (2, 0.0, 0.0));
        assert_eq!(face_uv(2, false, [-1.0, 1.0, -1.0]), (2, 1.0, 1.0));
        // face 3: (-1,-1,-1)->(0,0), (-1,-1,1)->(1,0)
        assert_eq!(face_uv(0, false, [-1.0, -1.0, -1.0]), (3, 0.0, 0.0));
        assert_eq!(face_uv(0, false, [-1.0, -1.0, 1.0]), (3, 1.0, 0.0));
        // face 4: (-1,-1,-1)->(0,0), (-1,-1,1)->(0,1), (1,-1,1)->(1,1)
        assert_eq!(face_uv(1, false, [-1.0, -1.0, -1.0]), (4, 0.0, 0.0));
        assert_eq!(face_uv(1, false, [-1.0, -1.0, 1.0]), (4, 0.0, 1.0));
        assert_eq!(face_uv(1, false, [1.0, -1.0, 1.0]), (4, 1.0, 1.0));
        // face 5: (-1,1,1)->(0,0), (-1,1,-1)->(0,1), (1,1,1)->(1,0)
        assert_eq!(face_uv(1, true, [-1.0, 1.0, 1.0]), (5, 0.0, 0.0));
        assert_eq!(face_uv(1, true, [-1.0, 1.0, -1.0]), (5, 0.0, 1.0));
        assert_eq!(face_uv(1, true, [1.0, 1.0, 1.0]), (5, 1.0, 0.0));
    }

    #[test]
    fn blur_constants_match_java_int_division() {
        assert_eq!(blur_offset(0), (-0.5 / 256.0, -0.5 / 256.0));
        assert_eq!(blur_offset(1), (0.0, -0.5 / 256.0));
        assert_eq!(blur_offset(2), (-0.5 / 256.0, 0.0));
        assert_eq!(blur_offset(3), (0.0, 0.0));
        let a: Vec<f32> = (0..4).map(|j| blur_alpha(j) * 255.0).collect();
        assert_eq!(a, vec![255.0, 127.0, 85.0, 63.0]);
    }

    #[test]
    fn center_pixel_looks_at_expected_face() {
        // faces 0..5 get distinct grey levels
        let cube = CubeMap {
            faces: [
                solid(10),
                solid(20),
                solid(30),
                solid(40),
                solid(50),
                solid(60),
            ],
        };
        // yaw 0, pitch 0: centre is the front face
        let f = cube.render(64, 64, 0.0, 0.0, false);
        assert_eq!(f[(32 * 64 + 32) * 3], 10);
        // vanilla yaw = -spin; spin 90 => yaw -90: view turns toward... find which face
        let f = cube.render(64, 64, 0.0, -90.0, false);
        assert_eq!(f[(32 * 64 + 32) * 3], 20); // right (+90) face, same as vanilla spin direction
        // pitch 90 looks down in vanilla (rotateX(+90) after the flip) -> down face? check up/down
        let up = cube.render(64, 64, -90.0, 0.0, false)[(32 * 64 + 32) * 3];
        let down = cube.render(64, 64, 90.0, 0.0, false)[(32 * 64 + 32) * 3];
        assert_eq!((up, down), (50, 60));
    }

    #[test]
    fn pitch_10_moves_horizon_up() {
        // side faces: top half (v<0.5) white, bottom half black => boundary is the horizon
        let side = Face {
            w: 2,
            h: 64,
            rgb: [vec![255u8; 6 * 32], vec![0u8; 6 * 32]].concat(),
        };
        let cube = CubeMap {
            faces: [
                side.clone(),
                side.clone(),
                side.clone(),
                side.clone(),
                solid(128),
                solid(128),
            ],
        };
        let h = 400;
        let f = cube.render(400, h, VANILLA_PITCH, 0.0, false);
        let col = |y: usize| f[(y * 400 + 200) * 3];
        // first row darker than mid-grey after the sky/white part
        let boundary = (0..h - 1)
            .find(|&y| col(y) == 255 || col(y) > 128)
            .and_then(|_| (0..h).find(|&y| col(y) < 128))
            .unwrap();
        let expect = h as f64 / 2.0
            - (VANILLA_PITCH.to_radians().tan() / (FOV_Y / 2.0).tan()) * h as f64 / 2.0;
        assert!(
            (boundary as f64 - expect).abs() < 2.0,
            "{boundary} vs {expect}"
        );
    }

    /// Real-image seam check; run with `PANO_DIR=/path cargo test -- --ignored edge`.
    #[test]
    #[ignore]
    fn edge_continuity_real_images() {
        let dir = std::env::var("PANO_DIR").unwrap();
        let cube = load_dir(std::path::Path::new(&dir)).unwrap();
        let f = &cube.faces;
        // edge accessors: (face, which) -> Vec<[f32;3]> in increasing u (or v)
        let row = |fc: &Face, y: usize| -> Vec<[f32; 3]> {
            (0..fc.w)
                .map(|x| {
                    let i = (y * fc.w + x) * 3;
                    [fc.rgb[i] as f32, fc.rgb[i + 1] as f32, fc.rgb[i + 2] as f32]
                })
                .collect()
        };
        let col = |fc: &Face, x: usize| -> Vec<[f32; 3]> {
            (0..fc.h)
                .map(|y| {
                    let i = (y * fc.w + x) * 3;
                    [fc.rgb[i] as f32, fc.rgb[i + 1] as f32, fc.rgb[i + 2] as f32]
                })
                .collect()
        };
        let d = |a: &[[f32; 3]], b: &[[f32; 3]]| -> f32 {
            a.iter()
                .zip(b)
                .map(|(p, q)| (0..3).map(|c| (p[c] - q[c]).abs()).sum::<f32>() / 3.0)
                .sum::<f32>()
                / a.len() as f32
        };
        let rev = |a: Vec<[f32; 3]>| -> Vec<[f32; 3]> { a.into_iter().rev().collect() };
        let w = f[0].w - 1;
        let h = f[0].h - 1;
        for i in 0..4 {
            let a = col(&f[i], w);
            let b = col(&f[(i + 1) % 4], 0);
            println!("side {i}->{}: {:.2}", (i + 1) % 4, d(&a, &b));
        }
        // (name, edge of up/down face, matching side-face edge in the orientation the vertex layout implies)
        type Edge = Vec<[f32; 3]>;
        let cases: Vec<(&str, Edge, Edge)> = vec![
            ("up/front", row(&f[4], h), row(&f[0], 0)),
            ("up/right", rev(col(&f[4], w)), row(&f[1], 0)),
            ("up/back", rev(row(&f[4], 0)), row(&f[2], 0)),
            ("up/left", col(&f[4], 0), row(&f[3], 0)),
            ("dn/front", row(&f[5], 0), row(&f[0], h)),
            ("dn/right", col(&f[5], w), row(&f[1], h)),
            ("dn/back", rev(row(&f[5], h)), row(&f[2], h)),
            ("dn/left", rev(col(&f[5], 0)), row(&f[3], h)),
        ];
        for (n, a, b) in cases {
            println!(
                "{n}: matched {:.2}  reversed {:.2}",
                d(&a, &b),
                d(&rev(a.clone()), &b)
            );
        }
    }
}
