//! A textured 3D player model: each body part is a box whose faces map to
//! the standard 64×64 skin layout. Faces are back-face culled and drawn
//! with a depth buffer (see `gpu`). Worn 3D cosmetics are drawn with it,
//! placed exactly as the game places them.

use std::{cell::Cell, f32::consts::PI};

use arctic_core::cosmetic_models::{Animation, Geometry, Mesh as MeshModel};
use arctic_core::cosmetics::Fit;
use arctic_core::skins::Variant;
use eframe::egui::{self, Color32, Pos2, Rect, TextureId, pos2};

/// Model height in skin pixels (feet at 0, top of head at 32).
const HEIGHT: f32 = 32.0;
/// Camera distance for the slight perspective.
const CAMERA: f32 = 90.0;
/// How much nearer each later cube of a cosmetic is drawn (skin pixels, far below what shows).
const CUBE_NUDGE: f32 = 0.002;

/// Whether a face with outward normal `n` can be seen from the camera (at `CAMERA` on +z, with
/// the preview's perspective): judged from where the face is, not as if seen from infinitely far,
/// or faces seen at a slant (a brim's underside as you tilt) vanish before they should.
fn faces_viewer(n: V3, corners: &[V3; 4]) -> bool {
    let mid: V3 = std::array::from_fn(|i| corners.iter().map(|c| c[i]).sum::<f32>() / 4.0);
    let to_camera = [-mid[0], -mid[1], CAMERA - mid[2]];
    let len = (n[0] * n[0] + n[1] * n[1] + n[2] * n[2]).sqrt().max(1e-6);
    (n[0] * to_camera[0] + n[1] * to_camera[1] + n[2] * to_camera[2]) / len > 1e-3
}

#[derive(Debug, Clone, Copy)]
pub struct Pose {
    /// Rotation around the vertical axis, radians (0 = facing the viewer).
    pub yaw: f32,
    pub pitch: f32,
    /// Arm and leg swing, radians.
    pub swing: f32,
}

pub(super) type V3 = [f32; 3];
type Uv = (f32, f32);
/// Corners (tl, tr, br, bl), outward normal and texture corners.
type BoxFace = ([V3; 4], V3, [Uv; 4]);
/// (min, size, base uv, overlay uv, pivot, angle, overlay inflate)
type PartLayout = (V3, V3, Uv, Uv, V3, f32, f32);

/// One box of the model.
struct Part {
    /// Local box corners.
    min: V3,
    max: V3,
    /// Texture origin and box size in texture pixels (w, h, d).
    uv: (f32, f32),
    size: V3,
    /// Rotation about the X axis around `pivot` (limb swing).
    pivot: V3,
    angle: f32,
    /// Turn the box around (the cape's texture front faces backwards).
    flip: bool,
}

pub(super) struct Face {
    pub(super) corners: [V3; 4],
    pub(super) uv: [Pos2; 4],
    pub(super) depth: f32,
    pub(super) texture: TextureId,
    pub(super) glow: Option<TextureId>,
    /// Multiplies the texture (white for the player and cuboid cosmetics;
    /// the shading and vertex colors of a mesh).
    pub(super) tint: Color32,
}

/// A 3D cosmetic to draw: its geometry and texture.
#[derive(Clone, Copy)]
pub struct Worn<'a> {
    pub geometry: &'a Geometry,
    pub texture: TextureId,
    pub glow: Option<TextureId>,
    pub animation: Option<&'a Animation>,
    pub time: Option<f64>,
    pub swing: f32,
    /// How the wearer moved it (or mirrored it).
    pub fit: Fit,
}

/// A sculpted cosmetic to draw: its mesh and textures.
#[derive(Clone, Copy)]
pub struct WornMesh<'a> {
    pub mesh: &'a MeshModel,
    /// One texture per image embedded in the mesh.
    pub textures: &'a [TextureId],
    /// A plain white texel, for parts painted with vertex colors alone.
    pub white: TextureId,
    /// Seconds into the idle animation (`None`: the authored rest pose).
    pub time: Option<f64>,
    /// The wearer's arm and leg swing, radians: pieces on a limb follow it.
    pub swing: f32,
    pub fit: Fit,
}

/// A point of a worn cosmetic where the wearer's fit puts it (the preview's space: y up, the face
/// toward +z, in pixels).
fn fitted(p: V3, fit: Fit) -> V3 {
    [
        if fit.mirror { -p[0] } else { p[0] },
        p[1] + f32::from(fit.up) * 0.5,
        p[2] + f32::from(fit.forward) * 0.5,
    ]
}

#[derive(Clone, Copy)]
struct View<'a> {
    transform: &'a dyn Fn(V3) -> V3,
    fit: Fit,
    radius: Option<&'a Cell<f32>>,
}

impl<'a> View<'a> {
    fn new(transform: &'a dyn Fn(V3) -> V3) -> Self {
        Self {
            transform,
            fit: Fit::default(),
            radius: None,
        }
    }

    fn point(self, p: V3) -> V3 {
        (self.transform)(fitted(p, self.fit))
    }

    fn corners<const N: usize>(self, corners: [V3; N]) -> [V3; N] {
        corners.map(|p| {
            let p = fitted(p, self.fit);
            if let Some(radius) = self.radius {
                // Yaw preserves the horizontal distance to the turning axis. Measure it
                // before pitch and culling so the fit holds as the whole model turns.
                radius.set(radius.get().max(p[0].hypot(p[2])));
            }
            (self.transform)(p)
        })
    }
}

/// Where a piece that follows a limb turns (the shoulder or hip height in the preview) and which way:
/// arms and legs swing in opposite directions, as `parts` has them.
fn limb(root: &str, swing: f32) -> Option<(f32, f32)> {
    match root.to_ascii_lowercase().replace('_', "").as_str() {
        "rightarm" => Some((22.0, swing)),
        "leftarm" => Some((22.0, -swing)),
        "rightleg" => Some((12.0, -swing)),
        "leftleg" => Some((12.0, swing)),
        _ => None,
    }
}

/// Draw the player into `rect`. `cape` is a 64×32 cape texture.
#[allow(clippy::too_many_arguments)]
pub fn paint(
    painter: &egui::Painter,
    rect: Rect,
    skin: TextureId,
    variant: Variant,
    has_overlay: bool,
    cape: Option<TextureId>,
    cosmetics: &[Worn],
    meshes: &[WornMesh],
    pose: Pose,
) {
    paint_zoomed(
        painter,
        rect,
        skin,
        variant,
        has_overlay,
        cape,
        cosmetics,
        meshes,
        pose,
        Zoom::default(),
    );
}

/// The player's zoom in the big preview: `factor` times the fitted size, with the point at
/// `focus` (height in skin pixels, feet at 0) staying where it is.
#[derive(Debug, Clone, Copy)]
pub struct Zoom {
    pub factor: f32,
    pub focus: f32,
}

impl Default for Zoom {
    fn default() -> Self {
        Self {
            factor: 1.0,
            focus: HEIGHT / 2.0,
        }
    }
}

/// [`paint`], zoomed.
#[allow(clippy::too_many_arguments)]
pub fn paint_zoomed(
    painter: &egui::Painter,
    rect: Rect,
    skin: TextureId,
    variant: Variant,
    has_overlay: bool,
    cape: Option<TextureId>,
    cosmetics: &[Worn],
    meshes: &[WornMesh],
    pose: Pose,
    zoom: Zoom,
) {
    // Zooming slides the figure down on screen (toward the face); tilt around the body point that
    // stays at the middle of the frame, or the pitch swings the figure around a point far below it.
    let pivot_y = (zoom.focus - HEIGHT / 2.0) * (zoom.factor - 1.0) / zoom.factor.max(0.1);
    let radius = Cell::new(0.0);
    let transform = |p| rotate_view_about(p, pose, pivot_y);
    let view = View {
        radius: Some(&radius),
        ..View::new(&transform)
    };
    let mut faces = build_faces(
        &parts(variant, has_overlay, pose.swing),
        skin,
        64.0,
        64.0,
        view,
    );
    if let Some(cape) = cape.filter(|_| {
        !cosmetics.iter().any(|worn| {
            worn.geometry
                .bones
                .iter()
                .any(|bone| bone.parent.is_none() && bone.name == "cape")
        })
    }) {
        faces.extend(build_faces(
            &[cape_part(pose.swing)],
            cape,
            64.0,
            32.0,
            view,
        ));
    }
    for worn in cosmetics {
        faces.extend(cosmetic_faces(
            worn,
            View {
                fit: worn.fit,
                ..view
            },
        ));
    }
    for worn in meshes {
        faces.extend(mesh_faces(
            worn,
            View {
                fit: worn.fit,
                ..view
            },
        ));
    }
    // One depth order for body, cape and cosmetics, so each hides the others
    // correctly; consecutive faces with the same texture share a mesh.
    faces.sort_by(|a, b| a.depth.total_cmp(&b.depth));
    // Wide wings need a smaller scale so their tips fit even at three-quarter yaw.
    let radius = radius.get();
    let perspective = CAMERA / (CAMERA - radius).max(1.0);
    let width_scale = if radius > 0.0 {
        1.08 * (rect.width() / 2.0 - 8.0).max(1.0) / (radius * perspective)
    } else {
        f32::INFINITY
    };
    let fitted = (rect.height() / (HEIGHT + 6.0)).min(width_scale);
    let scale = fitted * zoom.factor;
    // Grown around the focus, wherever the fit put it (wide wings make the figure smaller).
    let focus = zoom.focus - HEIGHT / 2.0;
    let center = rect.center() + egui::vec2(0.0, focus * fitted * (zoom.factor - 1.0));
    let project = |p: V3| -> Pos2 {
        let k = CAMERA / (CAMERA - p[2]);
        pos2(center.x + p[0] * scale * k, center.y - p[1] * scale * k)
    };
    super::gpu::draw(painter, &faces, &project);
}

/// Visible faces of all parts in view space, sorted far to near.
fn build_faces(
    parts: &[Part],
    texture: TextureId,
    tex_w: f32,
    tex_h: f32,
    view: View<'_>,
) -> Vec<Face> {
    let mut faces = Vec::with_capacity(parts.len() * 3);
    for part in parts {
        for (corners, normal, uv) in box_faces(part) {
            let place = |p: V3| part_transform(part, p);
            let n = sub(view.point(place(normal)), view.point(place([0.0; 3])));
            let corners = view.corners(corners.map(place));
            if !faces_viewer(n, &corners) {
                continue;
            }
            let depth = corners.iter().map(|c| c[2]).sum::<f32>() / 4.0;
            let uv = uv.map(|(u, v)| pos2(u / tex_w, v / tex_h));
            faces.push(Face {
                corners,
                uv,
                depth,
                texture,
                glow: None,
                tint: Color32::WHITE,
            });
        }
    }
    faces.sort_by(|a, b| a.depth.total_cmp(&b.depth));
    faces
}

/// The six faces of a box: corners (tl, tr, br, bl as seen from outside),
/// outward normal and texture corners.
fn box_faces(part: &Part) -> [BoxFace; 6] {
    let [x0, y0, z0] = part.min;
    let [x1, y1, z1] = part.max;
    let (u, v) = part.uv;
    let [w, h, d] = part.size;
    let rect = |u: f32, v: f32, w: f32, h: f32| [(u, v), (u + w, v), (u + w, v + h), (u, v + h)];
    [
        // Front (+z)
        (
            [[x0, y1, z1], [x1, y1, z1], [x1, y0, z1], [x0, y0, z1]],
            [0.0, 0.0, 1.0],
            rect(u + d, v + d, w, h),
        ),
        // Back (-z)
        (
            [[x1, y1, z0], [x0, y1, z0], [x0, y0, z0], [x1, y0, z0]],
            [0.0, 0.0, -1.0],
            rect(u + 2.0 * d + w, v + d, w, h),
        ),
        // Player's right (-x)
        (
            [[x0, y1, z0], [x0, y1, z1], [x0, y0, z1], [x0, y0, z0]],
            [-1.0, 0.0, 0.0],
            rect(u, v + d, d, h),
        ),
        // Player's left (+x)
        (
            [[x1, y1, z1], [x1, y1, z0], [x1, y0, z0], [x1, y0, z1]],
            [1.0, 0.0, 0.0],
            rect(u + d + w, v + d, d, h),
        ),
        // Top (+y)
        (
            [[x0, y1, z0], [x1, y1, z0], [x1, y1, z1], [x0, y1, z1]],
            [0.0, 1.0, 0.0],
            rect(u + d, v, w, d),
        ),
        // Bottom (-y)
        (
            [[x0, y0, z1], [x1, y0, z1], [x1, y0, z0], [x0, y0, z0]],
            [0.0, -1.0, 0.0],
            rect(u + d + w, v, w, d),
        ),
    ]
}

fn part_transform(part: &Part, p: V3) -> V3 {
    let mut p = p;
    if part.flip {
        // Half turn around the box's vertical center line.
        let cx = (part.min[0] + part.max[0]) / 2.0;
        let cz = (part.min[2] + part.max[2]) / 2.0;
        p = [2.0 * cx - p[0], p[1], 2.0 * cz - p[2]];
    }
    if part.angle != 0.0 {
        let (s, c) = part.angle.sin_cos();
        let [_, py, pz] = part.pivot;
        let (y, z) = (p[1] - py, p[2] - pz);
        p = [p[0], py + y * c - z * s, pz + y * s + z * c];
    }
    p
}

fn rotate_view(p: V3, pose: Pose) -> V3 {
    rotate_view_about(p, pose, 0.0)
}

/// Like [`rotate_view`], with the pitch turning around `pivot_y` above the body's middle.
fn rotate_view_about(p: V3, pose: Pose, pivot_y: f32) -> V3 {
    // Center the model vertically so it turns around its middle.
    let (x, y, z) = (p[0], p[1] - HEIGHT / 2.0, p[2]);
    let (sy, cy) = pose.yaw.sin_cos();
    let (x, z) = (x * cy + z * sy, -x * sy + z * cy);
    let (sp, cp) = pose.pitch.sin_cos();
    let y = y - pivot_y;
    let (y, z) = (y * cp - z * sp, y * sp + z * cp);
    [x, y + pivot_y, z]
}

fn sub(a: V3, b: V3) -> V3 {
    [a[0] - b[0], a[1] - b[1], a[2] - b[2]]
}

/// A box of size (w, h, d) at `min`, grown by `inflate` on every side.
fn cuboid(min: V3, size: V3, uv: (f32, f32), inflate: f32, pivot: V3, angle: f32) -> Part {
    Part {
        min: [min[0] - inflate, min[1] - inflate, min[2] - inflate],
        max: [
            min[0] + size[0] + inflate,
            min[1] + size[1] + inflate,
            min[2] + size[2] + inflate,
        ],
        uv,
        size,
        pivot,
        angle,
        flip: false,
    }
}

fn parts(variant: Variant, overlay: bool, swing: f32) -> Vec<Part> {
    let arm = if variant == Variant::Slim { 3.0 } else { 4.0 };
    let shoulder_r = [-4.0 - arm / 2.0, 22.0, 0.0];
    let shoulder_l = [4.0 + arm / 2.0, 22.0, 0.0];
    let hip = [0.0, 12.0, 0.0];
    let none = [0.0; 3];
    let layout: [PartLayout; 6] = [
        (
            [-4.0, 24.0, -4.0],
            [8.0, 8.0, 8.0],
            (0.0, 0.0),
            (32.0, 0.0),
            none,
            0.0,
            0.5,
        ),
        (
            [-4.0, 12.0, -2.0],
            [8.0, 12.0, 4.0],
            (16.0, 16.0),
            (16.0, 32.0),
            none,
            0.0,
            0.25,
        ),
        (
            [-4.0 - arm, 12.0, -2.0],
            [arm, 12.0, 4.0],
            (40.0, 16.0),
            (40.0, 32.0),
            shoulder_r,
            swing,
            0.25,
        ),
        (
            [4.0, 12.0, -2.0],
            [arm, 12.0, 4.0],
            (32.0, 48.0),
            (48.0, 48.0),
            shoulder_l,
            -swing,
            0.25,
        ),
        (
            [-4.0, 0.0, -2.0],
            [4.0, 12.0, 4.0],
            (0.0, 16.0),
            (0.0, 32.0),
            hip,
            -swing,
            0.25,
        ),
        (
            [0.0, 0.0, -2.0],
            [4.0, 12.0, 4.0],
            (16.0, 48.0),
            (0.0, 48.0),
            hip,
            swing,
            0.25,
        ),
    ];
    let mut parts = Vec::with_capacity(12);
    for (i, (min, size, uv, over, pivot, angle, inflate)) in layout.into_iter().enumerate() {
        parts.push(cuboid(min, size, uv, 0.0, pivot, angle));
        // Legacy skins only have the hat layer.
        if overlay || i == 0 {
            parts.push(cuboid(min, size, over, inflate, pivot, angle));
        }
    }
    parts
}

/// Cape hanging from the shoulders, swaying a little with the walk.
fn cape_part(swing: f32) -> Part {
    let mut part = cuboid(
        [-5.0, 8.0, -3.2],
        [10.0, 16.0, 1.0],
        (0.0, 0.0),
        0.0,
        [0.0, 24.0, -2.0],
        0.0,
    );
    part.flip = true;
    part.angle = 0.18 + swing.abs() * 0.25;
    part
}

/// Draw one cosmetic on its own, turning slowly, fitted to `rect`.
pub fn paint_cosmetic(painter: &egui::Painter, rect: Rect, key: &str, worn: Worn, yaw: f32) {
    paint_turning(painter, rect, key, yaw, |view| {
        cosmetic_faces(&worn, View::new(view))
    });
}

/// The same for a sculpted cosmetic.
pub fn paint_mesh_cosmetic(
    painter: &egui::Painter,
    rect: Rect,
    key: &str,
    worn: WornMesh,
    yaw: f32,
) {
    paint_turning(painter, rect, key, yaw, |view| {
        mesh_faces(&worn, View::new(view))
    });
}

thread_local! {
    /// Each item's middle and radius (see `bounds`), by its key.
    static BOUNDS: std::cell::RefCell<std::collections::HashMap<String, Option<(V3, f32)>>> =
        std::cell::RefCell::new(std::collections::HashMap::new());
}
/// Items whose bounds are kept (far more than any page shows).
const MAX_BOUNDS: usize = 512;

/// The middle of an item's box and the radius of the sphere around it. Every face shows from
/// one of six sides, so the corners come from all six, turned back: seen only from the front,
/// a box's depth is just its front face, and its middle is off (the item swings aside as it turns).
fn bounds(faces_of: &impl Fn(&dyn Fn(V3) -> V3) -> Vec<Face>) -> Option<(V3, f32)> {
    type Turn = fn(V3) -> V3;
    let sides: [(Turn, Turn); 6] = [
        (|p| p, |p| p),
        (|p| [-p[0], p[1], -p[2]], |p| [-p[0], p[1], -p[2]]),
        (|p| [p[2], p[1], -p[0]], |p| [-p[2], p[1], p[0]]),
        (|p| [-p[2], p[1], p[0]], |p| [p[2], p[1], -p[0]]),
        (|p| [p[0], p[2], -p[1]], |p| [p[0], -p[2], p[1]]),
        (|p| [p[0], -p[2], p[1]], |p| [p[0], p[2], -p[1]]),
    ];
    let mut corners: Vec<V3> = Vec::new();
    for (turn, back) in sides {
        corners.extend(faces_of(&turn).iter().flat_map(|f| f.corners).map(back));
    }
    if corners.is_empty() {
        return None;
    }
    let (mut lo, mut hi) = ([f32::MAX; 3], [f32::MIN; 3]);
    for c in &corners {
        for i in 0..3 {
            lo[i] = lo[i].min(c[i]);
            hi[i] = hi[i].max(c[i]);
        }
    }
    let mid: V3 = std::array::from_fn(|i| (lo[i] + hi[i]) / 2.0);
    let radius = corners
        .iter()
        .map(|c| (0..3).map(|i| (c[i] - mid[i]).powi(2)).sum::<f32>().sqrt())
        .fold(0.5, f32::max);
    Some((mid, radius))
}

/// Draws the faces `faces_of` makes for a view, turned around their own middle.
fn paint_turning(
    painter: &egui::Painter,
    rect: Rect,
    key: &str,
    yaw: f32,
    faces_of: impl Fn(&dyn Fn(V3) -> V3) -> Vec<Face>,
) {
    let pose = Pose {
        yaw,
        pitch: 0.25,
        swing: 0.0,
    };
    // Turned around its own middle (not the wearer's), and sized from the
    // sphere around it, so it stays put and keeps its size while it turns.
    // Measured once per item: the same model always gives the same middle.
    let Some((mid, radius)) = BOUNDS.with(|cache| {
        let mut cache = cache.borrow_mut();
        if cache.len() > MAX_BOUNDS {
            cache.clear();
        }
        *cache
            .entry(key.to_owned())
            .or_insert_with(|| bounds(&faces_of))
    }) else {
        return;
    };
    // rotate_view turns around HEIGHT / 2; move the middle there first.
    let view = |p: V3| {
        rotate_view(
            [p[0] - mid[0], p[1] - mid[1] + HEIGHT / 2.0, p[2] - mid[2]],
            pose,
        )
    };
    let mut faces = faces_of(&view);
    faces.sort_by(|a, b| a.depth.total_cmp(&b.depth));
    let scale = rect.width().min(rect.height()) * 0.9 / (2.0 * radius);
    let center = rect.center();
    let project = |p: V3| pos2(center.x + p[0] * scale, center.y - p[1] * scale);
    super::gpu::draw(painter, &faces, &project);
}

/// The triangles of a sculpted cosmetic, placed like the game places them:
/// vertices are in model space (as for cuboid cosmetics), moved by their
/// node, and the preview's z is the model's z flipped. Lit from the front
/// and above, on both sides (so a mesh reads the same whichever way its
/// triangles wind).
fn mesh_faces(worn: &WornMesh, view: View<'_>) -> Vec<Face> {
    use arctic_core::cosmetic_models::mesh::apply;
    let light = {
        let l: V3 = [0.35, 0.65, 0.68];
        let len = (l[0] * l[0] + l[1] * l[1] + l[2] * l[2]).sqrt();
        l.map(|x| x / len)
    };
    let world = worn.mesh.world(worn.time.map(|t| t as f32));
    let mut faces = Vec::with_capacity(worn.mesh.triangles());
    for prim in &worn.mesh.primitives {
        let material = prim.material.map(|m| &worn.mesh.materials[m]);
        let texture = material
            .and_then(|m| m.texture)
            .and_then(|i| worn.textures.get(i))
            .copied()
            .unwrap_or(worn.white);
        let base = material.map_or([1.0; 4], |m| m.base_color);
        let matrix = &world[prim.node];
        // The root node says which part of the player the piece follows.
        let mut root = prim.node;
        while let Some(parent) = worn.mesh.nodes[root].parent {
            root = parent;
        }
        let turn = limb(&worn.mesh.nodes[root].name, worn.swing);
        let at = |i: u32| -> V3 {
            let p = apply(matrix, prim.positions[i as usize]);
            let mut p = [p[0], p[1], -p[2]];
            if let Some((pivot_y, angle)) = turn {
                // Around the shoulder or hip, as the limb itself turns (see `part_transform`).
                let (s, c) = angle.sin_cos();
                let y = p[1] - pivot_y;
                p = [p[0], pivot_y + y * c - p[2] * s, y * s + p[2] * c];
            }
            p
        };
        for tri in prim.indices.as_chunks::<3>().0 {
            // The travelling light (in the model's own space, as the game draws it).
            let glint = match (&worn.mesh.sheen, worn.time) {
                (Some(sheen), Some(t)) => {
                    let m = |i: u32| apply(matrix, prim.positions[i as usize]);
                    let (p0, p1, p2) = (m(tri[0]), m(tri[1]), m(tri[2]));
                    let centre = [
                        (p0[0] + p1[0] + p2[0]) / 3.0,
                        (p0[1] + p1[1] + p2[1]) / 3.0,
                        (p0[2] + p1[2] + p2[2]) / 3.0,
                    ];
                    let (u, v) = (sub(p1, p0), sub(p2, p0));
                    let nz = u[0] * v[1] - u[1] * v[0];
                    let len = (u[1] * v[2] - u[2] * v[1])
                        .hypot(u[2] * v[0] - u[0] * v[2])
                        .hypot(nz)
                        .max(1e-9);
                    sheen.at(centre, nz / len, t as f32)
                }
                _ => 0.0,
            };
            let [a, b, c] = view.corners(tri.map(at));
            let (u, v) = (sub(b, a), sub(c, a));
            let mut n = [
                u[1] * v[2] - u[2] * v[1],
                u[2] * v[0] - u[0] * v[2],
                u[0] * v[1] - u[1] * v[0],
            ];
            let len = (n[0] * n[0] + n[1] * n[1] + n[2] * n[2]).sqrt().max(1e-9);
            n = n.map(|x| x / len);
            if n[2] < 0.0 {
                n = n.map(|x| -x);
            }
            let shade = 0.5 + 0.5 * (n[0] * light[0] + n[1] * light[1] + n[2] * light[2]).max(0.0);
            let mut color = [0.0f32; 4];
            for &i in tri {
                let vc = prim.colors[i as usize];
                for k in 0..4 {
                    color[k] += vc[k] / 3.0;
                }
            }
            let to_u8 = |x: f32| (x.clamp(0.0, 1.0) * 255.0).round() as u8;
            let lit = |k: usize| -> f32 {
                let light = color[k] * base[k] * shade;
                match &worn.mesh.sheen {
                    Some(sheen) => light * (1.0 - glint) + sheen.tint[k] * glint,
                    None => light,
                }
            };
            let tint = Color32::from_rgba_unmultiplied(
                to_u8(lit(0)),
                to_u8(lit(1)),
                to_u8(lit(2)),
                to_u8(color[3] * base[3]),
            );
            let uv = |i: u32| {
                let t = prim.uvs[i as usize];
                pos2(t[0], t[1])
            };
            faces.push(Face {
                corners: [a, b, c, c],
                uv: [uv(tri[0]), uv(tri[1]), uv(tri[2]), uv(tri[2])],
                depth: (a[2] + b[2] + c[2]) / 3.0,
                texture,
                glow: None,
                tint,
            });
        }
    }
    faces
}

/// Model height in Java model space: Bedrock y (feet at 0, up) is 24 - y there.
const JAVA_HEIGHT: f32 = 24.0;
type Mat = [[f32; 3]; 3];

/// A bone's placement in Java model space: rotation, then translation.
#[derive(Clone, Copy)]
struct Placement {
    rot: Mat,
    at: V3,
}

impl Placement {
    const IDENTITY: Self = Self {
        rot: [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]],
        at: [0.0; 3],
    };

    fn apply(&self, p: V3) -> V3 {
        let r = &self.rot;
        [
            r[0][0] * p[0] + r[0][1] * p[1] + r[0][2] * p[2] + self.at[0],
            r[1][0] * p[0] + r[1][1] * p[1] + r[1][2] * p[2] + self.at[1],
            r[2][0] * p[0] + r[2][1] * p[1] + r[2][2] * p[2] + self.at[2],
        ]
    }

    /// Like Minecraft's ModelPart: move to `offset`, then rotate Z·Y·X.
    fn then(&self, offset: V3, degrees: V3) -> Self {
        let at = self.apply(offset);
        let [x, y, z] = degrees.map(f32::to_radians);
        let rot = mul(&self.rot, &mul(&rot_z(z), &mul(&rot_y(y), &rot_x(x))));
        Self { rot, at }
    }
}

fn mul(a: &Mat, b: &Mat) -> Mat {
    let mut out = [[0.0; 3]; 3];
    for (i, row) in out.iter_mut().enumerate() {
        for (j, cell) in row.iter_mut().enumerate() {
            *cell = (0..3).map(|k| a[i][k] * b[k][j]).sum();
        }
    }
    out
}

fn rot_x(a: f32) -> Mat {
    let (s, c) = a.sin_cos();
    [[1.0, 0.0, 0.0], [0.0, c, -s], [0.0, s, c]]
}

fn rot_y(a: f32) -> Mat {
    let (s, c) = a.sin_cos();
    [[c, 0.0, s], [0.0, 1.0, 0.0], [-s, 0.0, c]]
}

fn rot_z(a: f32) -> Mat {
    let (s, c) = a.sin_cos();
    [[c, -s, 0.0], [s, c, 0.0], [0.0, 0.0, 1.0]]
}

/// A bone's pivot in Java model space.
fn java_pivot(pivot: [f32; 3]) -> V3 {
    [pivot[0], JAVA_HEIGHT - pivot[1], pivot[2]]
}

/// Java model space to the preview's (y up, front toward +z), and back:
/// a half turn around x, so the same map both ways.
fn flip(p: V3) -> V3 {
    [p[0], -p[1], -p[2]]
}

/// Visible faces of a cosmetic: each bone placed like the game's model
/// parts, each cube's faces laid out with the preview's box UVs.
fn cosmetic_faces(worn: &Worn, view: View<'_>) -> Vec<Face> {
    let g = worn.geometry;
    let (tex_w, tex_h) = (g.texture_width as f32, g.texture_height as f32);
    let mut faces = Vec::new();
    let mut cubes = 0_u32;
    // Roots first, then children once their parent is placed (depth <= bones).
    let mut placed: Vec<(&str, Placement, V3)> = Vec::new();
    for _ in 0..g.bones.len() {
        for bone in &g.bones {
            if placed.iter().any(|(n, _, _)| *n == bone.name) {
                continue;
            }
            let parent = match &bone.parent {
                None => Some((Placement::IDENTITY, [0.0; 3])),
                Some(p) => placed
                    .iter()
                    .find(|(n, _, _)| n == p)
                    .map(|(_, at, pivot)| (*at, *pivot)),
            };
            let Some((parent_at, parent_pivot)) = parent else {
                continue;
            };
            let pivot = java_pivot(bone.pivot);
            let mut offset = sub(pivot, parent_pivot);
            let mut rotation = bone.rotation;
            if bone.parent.is_none() && bone.name == "cape" {
                rotation[0] += (worn.swing.abs() * 0.25).to_degrees();
            }
            if let Some(animation) = worn.animation {
                let pose = animation.sample(&bone.name, worn.time.unwrap_or(0.0));
                offset[0] += pose.position[0];
                offset[1] -= pose.position[1];
                offset[2] += pose.position[2];
                for (r, delta) in rotation.iter_mut().zip(pose.rotation) {
                    *r += delta;
                }
            }
            let at = parent_at.then(offset, rotation);
            placed.push((&bone.name, at, pivot));
            for cube in &bone.cubes {
                // Cubes inside each other share faces; the later one (a detail on the base)
                // comes a hair nearer, or the two flicker as the model turns.
                let nudge = cubes as f32 * CUBE_NUDGE;
                cubes += 1;
                faces.extend(
                    cube_faces(cube, pivot, &at, worn, tex_w, tex_h, view)
                        .into_iter()
                        .map(|mut f| {
                            for c in &mut f.corners {
                                c[2] += nudge;
                            }
                            f.depth += nudge;
                            f
                        }),
                );
            }
        }
    }
    faces
}

#[allow(clippy::too_many_arguments)]
fn cube_faces(
    cube: &arctic_core::cosmetic_models::Cube,
    pivot: V3,
    at: &Placement,
    worn: &Worn,
    tex_w: f32,
    tex_h: f32,
    view: View<'_>,
) -> Vec<Face> {
    let [w, h, d] = cube.size;
    // The cube in the bone's Java space (y down), grown by `inflate`.
    let min = [
        cube.origin[0] - pivot[0] - cube.inflate,
        JAVA_HEIGHT - cube.origin[1] - h - pivot[1] - cube.inflate,
        cube.origin[2] - pivot[2] - cube.inflate,
    ];
    let max = [
        min[0] + w + 2.0 * cube.inflate,
        min[1] + h + 2.0 * cube.inflate,
        min[2] + d + 2.0 * cube.inflate,
    ];
    // The same box in the preview's orientation, so its faces get the
    // preview's (already correct) box-UV layout.
    let (a, b) = (flip(min), flip(max));
    let part = cuboid(
        [a[0].min(b[0]), a[1].min(b[1]), a[2].min(b[2])],
        [w, h, d],
        (0.0, 0.0),
        0.0,
        [0.0; 3],
        0.0,
    );
    let part = Part {
        max: [a[0].max(b[0]), a[1].max(b[1]), a[2].max(b[2])],
        ..part
    };
    // The faces come in the same order as the cube's rectangles (north,
    // south, east, west, up, down); a face without a rectangle isn't drawn.
    let rects = cube.face_rects();
    let boxes = box_faces(&part);
    // The cube's own turn, around its pivot (the middle unless given), in
    // the bone's Java space.
    let turn = if cube.rotation == [0.0; 3] {
        Placement::IDENTITY
    } else {
        let mid = [
            cube.origin[0] + w / 2.0,
            cube.origin[1] + h / 2.0,
            cube.origin[2] + d / 2.0,
        ];
        let at_pivot = sub(java_pivot(cube.pivot.unwrap_or(mid)), pivot);
        let turned = Placement::IDENTITY.then([0.0; 3], cube.rotation);
        Placement {
            at: sub(at_pivot, turned.apply(at_pivot)),
            ..turned
        }
    };
    let place = |p: V3| {
        let world = at.apply(turn.apply(flip(p)));
        [world[0], JAVA_HEIGHT - world[1], -world[2]]
    };
    let origin = view.point(place([0.0; 3]));
    let mut out = Vec::new();
    for ((corners, normal, _), rect) in boxes.into_iter().zip(rects) {
        let Some([u, v, rw, rh]) = rect else {
            continue;
        };
        let n = sub(view.point(place(normal)), origin);
        let corners = view.corners(corners.map(place));
        if !faces_viewer(n, &corners) {
            continue;
        }
        let uv = [(u, v), (u + rw, v), (u + rw, v + rh), (u, v + rh)];
        let depth = corners.iter().map(|c| c[2]).sum::<f32>() / 4.0;
        out.push(Face {
            corners,
            uv: uv.map(|(u, v)| pos2(u / tex_w, v / tex_h)),
            depth,
            texture: worn.texture,
            glow: worn.glow,
            tint: if worn.glow.is_some() {
                let len = n[0].hypot(n[1]).hypot(n[2]).max(1e-6);
                let shade = ((n[0] * -0.36 + n[1] * 0.8 + n[2] * 0.48) / len).max(0.0);
                Color32::from_gray((210.0 + 45.0 * shade) as u8)
            } else {
                Color32::WHITE
            },
        });
    }
    out
}

/// Default idle pose: a gentle walk cycle.
pub fn idle_swing(time: f64) -> f32 {
    ((time * 1.6).sin() as f32) * 0.35
}

/// Clamp a dragged pitch to something that still reads as a person.
pub fn clamp_pitch(pitch: f32) -> f32 {
    pitch.clamp(-PI / 4.0, PI / 4.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pose(yaw: f32) -> Pose {
        Pose {
            yaw,
            pitch: 0.0,
            swing: 0.0,
        }
    }

    #[test]
    fn front_view_shows_the_front_and_what_the_camera_sees_from_below() {
        let view = |p: V3| rotate_view(p, pose(0.0));
        let head = [cuboid(
            [-4.0, 24.0, -4.0],
            [8.0, 8.0, 8.0],
            (0.0, 0.0),
            0.0,
            [0.0; 3],
            0.0,
        )];
        let faces = build_faces(&head, TextureId::default(), 64.0, 64.0, View::new(&view));
        // The camera is level with the body's middle, below the head: its front, and the
        // underside of the chin; never the sides or the top.
        assert_eq!(faces.len(), 2, "{}", faces.len());
        // Head front is at (8,8)-(16,16) in the texture.
        let front = faces
            .iter()
            .find(|f| f.uv[0] == pos2(8.0 / 64.0, 8.0 / 64.0))
            .expect("the front");
        assert_eq!(front.uv[2], pos2(16.0 / 64.0, 16.0 / 64.0));
    }

    #[test]
    fn angled_view_shows_three_faces() {
        let view = |p: V3| {
            rotate_view(
                p,
                Pose {
                    yaw: 0.6,
                    pitch: 0.3,
                    swing: 0.0,
                },
            )
        };
        let head = [cuboid(
            [-4.0, 24.0, -4.0],
            [8.0, 8.0, 8.0],
            (0.0, 0.0),
            0.0,
            [0.0; 3],
            0.0,
        )];
        assert_eq!(
            build_faces(&head, TextureId::default(), 64.0, 64.0, View::new(&view)).len(),
            3
        );
    }

    #[test]
    fn faces_are_sorted_far_to_near() {
        let view = |p: V3| rotate_view(p, pose(0.8));
        let faces = build_faces(
            &parts(Variant::Classic, true, 0.2),
            TextureId::default(),
            64.0,
            64.0,
            View::new(&view),
        );
        assert!(faces.windows(2).all(|w| w[0].depth <= w[1].depth));
        assert!(!faces.is_empty());
    }

    #[test]
    fn legacy_skins_skip_body_overlays() {
        assert_eq!(parts(Variant::Classic, true, 0.0).len(), 12);
        assert_eq!(parts(Variant::Slim, false, 0.0).len(), 7);
    }

    #[test]
    fn preview_fit_radius_is_constant_as_the_player_turns_and_tilts() {
        let mut body = parts(Variant::Classic, true, 0.0);
        // A wide, off-center piece must count even when its faces are turned away.
        body.push(cuboid(
            [12.0, 24.0, 1.0],
            [8.0, 4.0, 4.0],
            (0.0, 0.0),
            0.0,
            [0.0; 3],
            0.0,
        ));
        let expected = 20.0_f32.hypot(5.0);
        for yaw in [0.0, 0.7, PI] {
            for pitch in [-45.0_f32, -30.0, -15.0, 0.0, 15.0, 30.0, 45.0] {
                let pose = Pose {
                    pitch: pitch.to_radians(),
                    ..pose(yaw)
                };
                let radius = Cell::new(0.0);
                let transform = |p| rotate_view_about(p, pose, 5.0);
                let view = View {
                    radius: Some(&radius),
                    ..View::new(&transform)
                };
                assert!(!build_faces(&body, TextureId::default(), 64.0, 64.0, view).is_empty());
                assert_eq!(radius.get(), expected, "yaw {yaw}, pitch {pitch}");
            }
        }
    }

    #[test]
    fn a_halo_sits_above_the_head_facing_the_viewer() {
        let geometry = Geometry::parse(
            br#"{"minecraft:geometry":[{"description":{"texture_width":32,"texture_height":32},
                "bones":[{"name":"head","pivot":[0,24,0],"cubes":[{"origin":[-4,34,-5],"size":[8,1,1],"uv":[0,0]}]}]}]}"#,
        )
        .unwrap();
        let worn = Worn {
            geometry: &geometry,
            texture: TextureId::default(),
            glow: None,
            animation: None,
            time: None,
            swing: 0.0,
            fit: Fit::default(),
        };
        let view = |p: V3| p;
        let faces = cosmetic_faces(&worn, View::new(&view));
        assert!(!faces.is_empty());
        // Above the head (top at 32), toward the front (+z in the preview).
        for face in &faces {
            for c in face.corners {
                assert!((34.0..=35.0).contains(&c[1]), "{c:?}");
                assert!((4.0..=5.0).contains(&c[2]), "{c:?}");
            }
        }
    }

    #[test]
    fn a_fit_moves_and_mirrors_in_the_previews_space() {
        let moved = Fit {
            up: 2,
            forward: -1,
            mirror: false,
        };
        assert_eq!(fitted([3.0, 30.0, 4.0], moved), [3.0, 31.0, 3.5]);
        let other_side = Fit {
            mirror: true,
            ..Fit::default()
        };
        assert_eq!(fitted([5.0, 22.0, 0.0], other_side), [-5.0, 22.0, 0.0]);
    }

    fn faces_of(geometry_json: &str) -> Vec<([V3; 4], [Pos2; 4])> {
        let geometry =
            arctic_core::cosmetic_models::Geometry::parse(geometry_json.as_bytes()).unwrap();
        let worn = Worn {
            geometry: &geometry,
            texture: TextureId::default(),
            glow: None,
            animation: None,
            time: None,
            swing: 0.0,
            fit: Fit::default(),
        };
        // Seen from the front and from behind, so every face shows once.
        let mut out = Vec::new();
        for yaw in [0.3_f32, 3.4] {
            let view = |p: V3| {
                rotate_view(
                    p,
                    Pose {
                        yaw,
                        pitch: 0.4,
                        swing: 0.0,
                    },
                )
            };
            out.extend(
                cosmetic_faces(&worn, View::new(&view))
                    .into_iter()
                    .map(|f| (f.corners, f.uv)),
            );
        }
        out
    }

    fn one_cube(cube: &str) -> String {
        format!(
            r#"{{"minecraft:geometry":[{{"description":{{"texture_width":64,"texture_height":64}},
            "bones":[{{"name":"back","pivot":[0,24,0],"cubes":[{cube}]}}]}}]}}"#
        )
    }

    #[test]
    fn per_face_uv_matches_the_box_layout_it_replaces() {
        // Box UV at (4, 6) for a 6×8×2 cube, written out face by face:
        // w = 6, h = 8, d = 2.
        let boxed = one_cube(r#"{"origin":[-3,14,2],"size":[6,8,2],"uv":[4,6]}"#);
        let faces = one_cube(
            r#"{"origin":[-3,14,2],"size":[6,8,2],"uv":{
                "north":{"uv":[6,8],"uv_size":[6,8]},
                "south":{"uv":[14,8],"uv_size":[6,8]},
                "east":{"uv":[4,8],"uv_size":[2,8]},
                "west":{"uv":[12,8],"uv_size":[2,8]},
                "up":{"uv":[6,6],"uv_size":[6,2]},
                "down":{"uv":[12,6],"uv_size":[6,2]}}}"#,
        );
        assert_eq!(faces_of(&boxed), faces_of(&faces));
    }

    #[test]
    fn a_cube_turned_by_zero_degrees_stays_put_and_a_turn_moves_it() {
        let flat =
            r#"{"origin":[-4,14,2],"size":[8,8,1],"uv":{"north":{"uv":[0,0],"uv_size":[8,8]}}"#;
        let still = faces_of(&one_cube(&format!(r#"{flat},"rotation":[0,0,0]}}"#)));
        let plain = faces_of(&one_cube(&format!("{flat}}}")));
        assert_eq!(still, plain);
        let turned = faces_of(&one_cube(&format!(
            r#"{flat},"pivot":[0,18,2.5],"rotation":[0,0,90]}}"#
        )));
        assert_ne!(turned, plain);
        // Only the faces that were given are drawn.
        assert!(plain.len() <= 2 && !plain.is_empty());
    }
}
