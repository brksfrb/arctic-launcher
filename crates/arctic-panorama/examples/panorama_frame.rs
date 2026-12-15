//! Render one frame (PNG) or an MP4 of a captured panorama, for checking against other renderers:
//!   cargo run --release -p arctic-panorama --example panorama_frame -- <dir> <out.png> <seconds> [width height] [blur]
//!   cargo run --release -p arctic-panorama --example panorama_frame -- <dir> <out.mp4> <seconds|rotation> [width height fps]

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let [dir, out, time, rest @ ..] = args.as_slice() else {
        eprintln!(
            "usage: panorama_frame <dir> <out.png|out.mp4> <seconds|rotation> [width height [fps|blur]]"
        );
        std::process::exit(2);
    };
    let num = |i: usize, d: usize| rest.get(i).and_then(|v| v.parse().ok()).unwrap_or(d);
    let (w, h) = (num(0, 1920), num(1, 1080));
    let cube = arctic_panorama::cube::load_dir(std::path::Path::new(dir)).expect("faces");
    if out.ends_with(".mp4") {
        let full = time == "rotation";
        let rot = arctic_panorama::cube::dps_to_secs_per_rotation(arctic_panorama::VANILLA_DPS);
        let p = arctic_panorama::ExportParams {
            width: w,
            height: h,
            fps: num(2, 30) as u32,
            dps: arctic_panorama::VANILLA_DPS,
            seconds: if full {
                rot
            } else {
                time.parse().expect("seconds")
            },
            full_rotation: full,
            blur: false,
        };
        let start = std::time::Instant::now();
        let cancel = std::sync::atomic::AtomicBool::new(false);
        arctic_panorama::export_mp4(&cube, &p, std::path::Path::new(out), &cancel, &|_, _| {})
            .expect("export");
        println!(
            "{} frames in {:.1}s",
            p.frame_count(),
            start.elapsed().as_secs_f64()
        );
    } else {
        let t: f64 = time.parse().expect("seconds");
        let spin = arctic_panorama::cube::spin_at(t, arctic_panorama::VANILLA_DPS);
        let rgb = cube.render_spin(w, h, spin, rest.get(2).is_some_and(|v| v == "blur"));
        image::save_buffer(out, &rgb, w as u32, h as u32, image::ColorType::Rgb8).expect("save");
    }
}
