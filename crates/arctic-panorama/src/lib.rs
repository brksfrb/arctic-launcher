//! Minecraft's rotating title-screen panorama, from the six cube faces Arctic's "Capture panorama"
//! key (or vanilla) saves as `panorama_0.png` .. `panorama_5.png`: single frames, and an H.264 MP4
//! without FFmpeg (OpenH264 compiled in, pure-Rust MP4 muxer).
//!
//! The math is vanilla's `CubeMap.render` / `PanoramaRenderer.render`: 2 degrees per second
//! (180 s a turn), 85 degree vertical field of view, pitched 10 degrees down, yaw = -spin. Faces:
//! 0 front, 1 right (+90), 2 back, 3 left (270), 4 up, 5 down.

pub mod cube;
pub mod export;

pub use cube::{CubeMap, Face, VANILLA_DPS, VANILLA_PITCH};
pub use export::{ExportParams, export_mp4};

/// Why a panorama couldn't be loaded or exported.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Error(pub String);

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;

fn err(e: impl std::fmt::Display) -> Error {
    Error(e.to_string())
}

/// The file name of face `i` (0..6), as vanilla and the Arctic Client save it.
pub fn face_file(i: usize) -> String {
    format!("panorama_{i}.png")
}

/// Whether `dir` holds all six faces.
pub fn is_panorama_dir(dir: &std::path::Path) -> bool {
    (0..6).all(|i| dir.join(face_file(i)).is_file())
}

/// How many threads the CPU work uses: all cores but one (the launcher stays responsive).
fn threads() -> usize {
    std::thread::available_parallelism()
        .map(|n| n.get().saturating_sub(1).max(1))
        .unwrap_or(1)
}

/// Run `f(index, chunk)` over `buf` cut into `chunk`-sized pieces, the pieces spread over threads.
fn par_chunks<F>(buf: &mut [u8], chunk: usize, f: F)
where
    F: Fn(usize, &mut [u8]) + Sync,
{
    if chunk == 0 || buf.is_empty() {
        return;
    }
    let pieces = buf.len().div_ceil(chunk);
    let per = pieces.div_ceil(threads());
    std::thread::scope(|scope| {
        for (band, part) in buf.chunks_mut(per * chunk).enumerate() {
            let f = &f;
            scope.spawn(move || {
                for (i, c) in part.chunks_mut(chunk).enumerate() {
                    f(band * per + i, c);
                }
            });
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn par_chunks_visits_every_piece_once_in_place() {
        let mut v = vec![0u8; 1003];
        par_chunks(&mut v, 10, |i, c| {
            c.iter_mut().for_each(|b| *b = (i % 251) as u8)
        });
        for (n, b) in v.iter().enumerate() {
            assert_eq!(*b, ((n / 10) % 251) as u8);
        }
    }
}
