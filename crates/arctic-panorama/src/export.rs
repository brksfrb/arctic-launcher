//! H.264 (openh264, statically compiled) + MP4 (pure-Rust `mp4` crate) export.

use crate::cube::{CubeMap, spin_at};
use crate::{Error, Result, err};
use openh264::encoder::{
    BitRate, Complexity, Encoder, EncoderConfig, FrameRate, IntraFramePeriod, Profile, QpRange,
    RateControlMode, VuiConfig,
};
use openh264::formats::YUVSlices;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::sync_channel;

#[derive(Clone, Debug)]
pub struct ExportParams {
    pub width: usize,
    pub height: usize,
    pub fps: u32,
    pub dps: f64,
    /// Total duration in seconds.
    pub seconds: f64,
    /// Duration is exactly one full rotation: spread frames evenly over 360 degrees (seamless loop).
    pub full_rotation: bool,
    pub blur: bool,
}

impl ExportParams {
    pub fn frame_count(&self) -> usize {
        ((self.seconds * self.fps as f64).round() as usize).max(1)
    }
    /// Spin angle (degrees) of frame `i`.
    pub fn spin_of_frame(&self, i: usize) -> f64 {
        if self.full_rotation {
            360.0 * i as f64 / self.frame_count() as f64
        } else {
            spin_at(i as f64 / self.fps as f64, self.dps)
        }
    }
    fn bitrate(&self) -> u32 {
        // ~0.17 bits/pixel/frame at 30fps => ~10 Mbps 1080p30; slow pans compress well.
        let px = (self.width * self.height) as f64;
        (px * self.fps as f64 * 0.17).clamp(4.0e6, 80.0e6) as u32
    }
}

/// RGB8 -> planar I420 (BT.709 limited range), multithreaded.
pub fn rgb_to_i420(rgb: &[u8], w: usize, h: usize) -> Vec<u8> {
    let mut out = vec![0u8; w * h * 3 / 2];
    let (yp, uv) = out.split_at_mut(w * h);
    let (up, vp) = uv.split_at_mut(w * h / 4);
    let px = |x: usize, y: usize| {
        let i = (y * w + x) * 3;
        (rgb[i] as f32, rgb[i + 1] as f32, rgb[i + 2] as f32)
    };
    crate::par_chunks(yp, w, |y, row| {
        for (x, o) in row.iter_mut().enumerate() {
            let (r, g, b) = px(x, y);
            *o = (16.0 + (0.2126 * r + 0.7152 * g + 0.0722 * b) * 219.0 / 255.0 + 0.5) as u8;
        }
    });
    // The 2x2 average's (Y, Cb, Cr) difference terms for chroma pixel (cx, cy).
    let chroma = |cx: usize, cy: usize| {
        let (mut r, mut g, mut b) = (0.0, 0.0, 0.0);
        for (dx, dy) in [(0, 0), (1, 0), (0, 1), (1, 1)] {
            let (pr, pg, pb) = px(cx * 2 + dx, cy * 2 + dy);
            r += pr;
            g += pg;
            b += pb;
        }
        let (r, b) = (r / 4.0, b / 4.0);
        let yy = 0.2126 * r + 0.7152 * (g / 4.0) + 0.0722 * b;
        ((b - yy) / 1.8556, (r - yy) / 1.5748)
    };
    let level = |c: f32| (128.0 + c * 224.0 / 255.0 + 0.5).clamp(16.0, 240.0) as u8;
    crate::par_chunks(up, w / 2, |cy, row| {
        for (cx, o) in row.iter_mut().enumerate() {
            *o = level(chroma(cx, cy).0);
        }
    });
    crate::par_chunks(vp, w / 2, |cy, row| {
        for (cx, o) in row.iter_mut().enumerate() {
            *o = level(chroma(cx, cy).1);
        }
    });
    out
}

/// Split an Annex-B stream into NAL units (without start codes).
fn split_annexb(data: &[u8]) -> Vec<&[u8]> {
    let mut starts = Vec::new();
    let mut i = 0;
    while i + 3 <= data.len() {
        if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            starts.push(i + 3);
            i += 3;
        } else {
            i += 1;
        }
    }
    let mut nals = Vec::new();
    for (k, &s) in starts.iter().enumerate() {
        let mut e = if k + 1 < starts.len() {
            starts[k + 1] - 3
        } else {
            data.len()
        };
        while e > s && data[e - 1] == 0 {
            e -= 1;
        }
        nals.push(&data[s..e]);
    }
    nals
}

/// The error an export stopped by its `cancel` flag returns.
pub const CANCELLED: &str = "cancelled";

/// Export an MP4. `progress(done, total)` is called after each encoded frame.
pub fn export_mp4(
    cube: &CubeMap,
    p: &ExportParams,
    out: &Path,
    cancel: &AtomicBool,
    progress: &(dyn Fn(usize, usize) + Sync),
) -> Result<()> {
    if !p.width.is_multiple_of(2) || !p.height.is_multiple_of(2) {
        return Err(Error("width and height must be even".into()));
    }
    if p.fps == 0 || p.width == 0 || p.height == 0 || !p.seconds.is_finite() || p.seconds <= 0.0 {
        return Err(Error("nothing to export".into()));
    }
    let total = p.frame_count();
    let (tx, rx) = sync_channel::<Vec<u8>>(3);
    let tmp = out.with_extension("mp4.part");

    let result: Result<()> = std::thread::scope(|scope| {
        let producer = scope.spawn(move || {
            for i in 0..total {
                if cancel.load(Ordering::Relaxed) {
                    break;
                }
                let rgb = cube.render_spin(p.width, p.height, p.spin_of_frame(i), p.blur);
                if tx.send(rgb_to_i420(&rgb, p.width, p.height)).is_err() {
                    break;
                }
            }
        });

        let cfg = EncoderConfig::new()
            .bitrate(BitRate::from_bps(p.bitrate()))
            .max_frame_rate(FrameRate::from_hz(p.fps as f32))
            .rate_control_mode(RateControlMode::Quality)
            .qp(QpRange::new(10, 26))
            .profile(Profile::High)
            .complexity(Complexity::High)
            .skip_frames(false)
            .intra_frame_period(IntraFramePeriod::from_num_frames(p.fps * 2))
            .vui(VuiConfig::bt709());
        let mut enc = Encoder::with_api_config(openh264::OpenH264API::from_source(), cfg)
            .map_err(|e| Error(format!("H.264 encoder: {e}")))?;

        let file =
            std::fs::File::create(&tmp).map_err(|e| Error(format!("{}: {e}", tmp.display())))?;
        let mut writer: Option<mp4::Mp4Writer<_>> = None;
        let mut file = Some(std::io::BufWriter::new(file));
        let (w, h) = (p.width, p.height);
        let ts = p.fps * 1000;
        let mut done = 0usize;

        while let Ok(yuv) = rx.recv() {
            let src = YUVSlices::new(
                (
                    &yuv[..w * h],
                    &yuv[w * h..w * h * 5 / 4],
                    &yuv[w * h * 5 / 4..],
                ),
                (w, h),
                (w, w / 2, w / 2),
            );
            let bs = enc
                .encode(&src)
                .map_err(|e| Error(format!("H.264 encoder: {e}")))?;
            let annexb = bs.to_vec();
            let mut sample = Vec::with_capacity(annexb.len());
            let (mut sps, mut pps) = (None, None);
            let mut sync = false;
            for nal in split_annexb(&annexb) {
                match nal.first().map(|b| b & 0x1f) {
                    Some(7) => sps = Some(nal.to_vec()),
                    Some(8) => pps = Some(nal.to_vec()),
                    Some(t) => {
                        sync |= t == 5;
                        sample.extend_from_slice(&(nal.len() as u32).to_be_bytes());
                        sample.extend_from_slice(nal);
                    }
                    None => {}
                }
            }
            if writer.is_none() {
                let (Some(sps), Some(pps)) = (sps, pps) else {
                    return Err(Error("the encoder gave no SPS/PPS".into()));
                };
                let mut mw = mp4::Mp4Writer::write_start(
                    file.take().unwrap(),
                    &mp4::Mp4Config {
                        major_brand: "isom".parse().unwrap(),
                        minor_version: 512,
                        compatible_brands: ["isom", "iso2", "avc1", "mp41"]
                            .iter()
                            .map(|s| s.parse().unwrap())
                            .collect(),
                        timescale: 1000,
                    },
                )
                .map_err(err)?;
                mw.add_track(&mp4::TrackConfig {
                    track_type: mp4::TrackType::Video,
                    timescale: ts,
                    language: "und".into(),
                    media_conf: mp4::MediaConfig::AvcConfig(mp4::AvcConfig {
                        width: w as u16,
                        height: h as u16,
                        seq_param_set: sps,
                        pic_param_set: pps,
                    }),
                })
                .map_err(err)?;
                writer = Some(mw);
            }
            if !sample.is_empty() {
                writer
                    .as_mut()
                    .unwrap()
                    .write_sample(
                        1,
                        &mp4::Mp4Sample {
                            start_time: done as u64 * 1000,
                            duration: 1000,
                            rendering_offset: 0,
                            is_sync: sync,
                            bytes: sample.into(),
                        },
                    )
                    .map_err(err)?;
            }
            done += 1;
            progress(done, total);
        }
        drop(rx);
        producer
            .join()
            .map_err(|_| Error("render thread panicked".into()))?;
        if cancel.load(Ordering::Relaxed) {
            return Err(Error(CANCELLED.into()));
        }
        if let Some(mut mw) = writer {
            mw.write_end().map_err(err)?;
        }
        Ok(())
    });

    match result {
        Ok(()) => {
            std::fs::rename(&tmp, out).map_err(err)?;
            Ok(())
        }
        Err(e) => {
            let _ = std::fs::remove_file(&tmp);
            Err(e)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_spin_loops() {
        let p = ExportParams {
            width: 64,
            height: 36,
            fps: 30,
            dps: 12.0,
            seconds: 30.0,
            full_rotation: true,
            blur: false,
        };
        assert_eq!(p.frame_count(), 900);
        assert_eq!(p.spin_of_frame(0), 0.0);
        assert!((p.spin_of_frame(899) + 0.4 - 360.0).abs() < 1e-9);
    }

    #[test]
    fn annexb_split() {
        let d = [0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3];
        let n = split_annexb(&d);
        assert_eq!(n, vec![&[0x67, 1, 2][..], &[0x68, 3][..]]);
    }

    #[test]
    fn exports_a_playable_mp4() {
        let face = |c: u8| crate::Face {
            w: 8,
            h: 8,
            rgb: (0..8 * 8 * 3).map(|i| c.wrapping_add(i as u8)).collect(),
        };
        let cube = CubeMap {
            faces: [
                face(10),
                face(50),
                face(90),
                face(130),
                face(170),
                face(210),
            ],
        };
        let dir = tempfile::tempdir().unwrap();
        let out = dir.path().join("p.mp4");
        let p = ExportParams {
            width: 64,
            height: 36,
            fps: 10,
            dps: 120.0,
            seconds: 3.0,
            full_rotation: true,
            blur: true,
        };
        let seen = std::sync::Mutex::new(Vec::new());
        export_mp4(&cube, &p, &out, &AtomicBool::new(false), &|d, t| {
            seen.lock().unwrap().push((d, t))
        })
        .unwrap();
        assert_eq!(seen.lock().unwrap().last(), Some(&(30, 30)));
        let bytes = std::fs::read(&out).unwrap();
        assert_eq!(&bytes[4..8], b"ftyp");
        let reader =
            mp4::Mp4Reader::read_header(std::io::Cursor::new(&bytes), bytes.len() as u64).unwrap();
        let track = reader.tracks().values().next().unwrap();
        assert_eq!(track.sample_count(), 30);
        assert_eq!((track.width(), track.height()), (64, 36));
        assert!(!out.with_extension("mp4.part").exists());
    }

    #[test]
    fn cancelled_export_leaves_nothing() {
        let face = crate::Face {
            w: 2,
            h: 2,
            rgb: vec![9; 12],
        };
        let cube = CubeMap {
            faces: std::array::from_fn(|_| face.clone()),
        };
        let dir = tempfile::tempdir().unwrap();
        let out = dir.path().join("p.mp4");
        let p = ExportParams {
            width: 32,
            height: 32,
            fps: 30,
            dps: 2.0,
            seconds: 180.0,
            full_rotation: true,
            blur: false,
        };
        let cancel = AtomicBool::new(false);
        let e = export_mp4(&cube, &p, &out, &cancel, &|d, _| {
            if d == 5 {
                cancel.store(true, Ordering::Relaxed);
            }
        })
        .unwrap_err();
        assert_eq!(e.0, CANCELLED);
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
    }

    #[test]
    fn grey_converts_to_neutral_chroma() {
        let rgb = vec![128u8; 4 * 4 * 3];
        let yuv = rgb_to_i420(&rgb, 4, 4);
        assert!(yuv[16..].iter().all(|&c| c == 128));
    }
}
