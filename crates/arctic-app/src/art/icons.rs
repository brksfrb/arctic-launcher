//! Crisp vector icons drawn with strokes, so they match at every DPI and
//! don't depend on which glyphs the emoji font happens to have.

use std::f32::consts::TAU;

use eframe::egui::{Color32, Painter, Pos2, Rect, Shape, Stroke, Vec2, vec2};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Icon {
    Play,
    User,
    /// Five-point star outline (favorites).
    Star,
    /// Filled star.
    StarFilled,
    /// T-shirt (skins).
    Shirt,
    /// Two people (play together).
    Friends,
    /// A speech bubble (Chat).
    Chat,
    /// Discord mark.
    Discord,
    Layers,
    /// A compass (Discover).
    Compass,
    Gear,
    Info,
    Folder,
    Document,
    Plus,
    Trash,
    Check,
    ChevronDown,
    ChevronLeft,
    Close,
    Copy,
    Refresh,
    External,
    Stop,
    /// A picture: a frame with a mountain and a sun.
    Image,
    /// Arrow up out of a tray.
    Share,
    /// Arrow down into a tray.
    Import,
    /// Two stacked machines (local servers).
    Server,
    /// A block seen from a corner (Bedrock Edition).
    Cube,
    /// Closed padlock.
    Lock,
    /// Padlock with the shackle open.
    Unlock,
}

/// Draw `icon` centered in `rect` (square-ish, ~16-24 px works best).
pub fn draw(painter: &Painter, icon: Icon, rect: Rect, color: Color32) {
    let size = rect.width().min(rect.height());
    let c = rect.center();
    let s = size / 2.0;
    let stroke = Stroke::new((size * 0.09).max(1.4), color);
    let line = |a: Vec2, b: Vec2| painter.line_segment([c + a * s, c + b * s], stroke);
    let poly = |pts: &[Vec2], closed: bool| {
        let points: Vec<Pos2> = pts.iter().map(|p| c + *p * s).collect();
        if closed {
            painter.add(Shape::closed_line(points, stroke));
        } else {
            painter.add(Shape::line(points, stroke));
        }
    };
    match icon {
        Icon::Play => {
            let pts = [vec2(-0.45, -0.7), vec2(0.7, 0.0), vec2(-0.45, 0.7)];
            painter.add(Shape::convex_polygon(
                pts.iter().map(|p| c + *p * s).collect(),
                color,
                Stroke::NONE,
            ));
        }
        Icon::User => {
            painter.circle_stroke(c + vec2(0.0, -0.38) * s, 0.3 * s, stroke);
            // Shoulders: upper half of an ellipse, closed along the bottom.
            let shoulders: Vec<Pos2> = (0..=16)
                .map(|i| {
                    let a = std::f32::consts::PI * (1.0 + i as f32 / 16.0);
                    c + vec2(a.cos() * 0.7, 0.8 + a.sin() * 0.62) * s
                })
                .collect();
            painter.add(Shape::closed_line(shoulders, stroke));
        }
        Icon::Star | Icon::StarFilled => {
            let points: Vec<Pos2> = (0..10)
                .map(|i| {
                    let r = if i % 2 == 0 { 0.8 } else { 0.36 };
                    let a = -std::f32::consts::FRAC_PI_2 + i as f32 * std::f32::consts::PI / 5.0;
                    c + vec2(a.cos(), a.sin()) * r * s
                })
                .collect();
            if icon == Icon::StarFilled {
                // Concave shape: fill as a fan around the center.
                let mut mesh = eframe::egui::Mesh::default();
                mesh.colored_vertex(c, color);
                for p in &points {
                    mesh.colored_vertex(*p, color);
                }
                for i in 0..10u32 {
                    mesh.add_triangle(0, 1 + i, 1 + (i + 1) % 10);
                }
                painter.add(Shape::mesh(mesh));
            } else {
                painter.add(Shape::closed_line(points, stroke));
            }
        }
        Icon::Shirt => {
            poly(
                &[
                    vec2(-0.3, -0.7),
                    vec2(-0.8, -0.45),
                    vec2(-0.62, -0.05),
                    vec2(-0.42, -0.14),
                    vec2(-0.42, 0.75),
                    vec2(0.42, 0.75),
                    vec2(0.42, -0.14),
                    vec2(0.62, -0.05),
                    vec2(0.8, -0.45),
                    vec2(0.3, -0.7),
                    vec2(0.0, -0.5),
                ],
                true,
            );
        }
        Icon::Friends => {
            let person = |dx: f32, scale: f32| {
                let head = c + vec2(dx, -0.3 * scale) * s;
                painter.circle_stroke(head, 0.24 * scale * s, stroke);
                let body: Vec<Pos2> = (0..=12)
                    .map(|i| {
                        let a = std::f32::consts::PI * (1.0 + i as f32 / 12.0);
                        c + vec2(dx + a.cos() * 0.5 * scale, 0.75 + a.sin() * 0.5 * scale) * s
                    })
                    .collect();
                painter.add(Shape::line(body, stroke));
            };
            person(-0.36, 0.9);
            person(0.4, 0.8);
        }
        Icon::Chat => {
            poly(
                &[
                    vec2(-0.72, -0.62),
                    vec2(0.72, -0.62),
                    vec2(0.72, 0.34),
                    vec2(-0.18, 0.34),
                    vec2(-0.56, 0.72),
                    vec2(-0.48, 0.34),
                    vec2(-0.72, 0.34),
                ],
                true,
            );
        }
        Icon::Discord => {
            // Minimalist rounded Discord silhouette + two eyes, centered at y = 0.
            poly(
                &[
                    vec2(-0.52, -0.56),
                    vec2(-0.22, -0.46),
                    vec2(0.22, -0.46),
                    vec2(0.52, -0.56),
                    vec2(0.76, -0.14),
                    vec2(0.78, 0.38),
                    vec2(0.42, 0.56),
                    vec2(0.24, 0.38),
                    vec2(-0.24, 0.38),
                    vec2(-0.42, 0.56),
                    vec2(-0.78, 0.38),
                    vec2(-0.76, -0.14),
                ],
                true,
            );
            painter.circle_filled(c + vec2(-0.26, 0.0) * s, 0.12 * s, color);
            painter.circle_filled(c + vec2(0.26, 0.0) * s, 0.12 * s, color);
        }
        Icon::Layers => {
            for dy in [-0.45, 0.0, 0.45] {
                let d = vec2(0.0, dy);
                poly(
                    &[
                        d + vec2(-0.75, 0.0),
                        d + vec2(0.0, -0.32),
                        d + vec2(0.75, 0.0),
                        d + vec2(0.0, 0.32),
                    ],
                    true,
                );
            }
        }
        Icon::Compass => {
            let ring: Vec<Vec2> = (0..40)
                .map(|i| Vec2::angled(i as f32 / 40.0 * TAU) * 0.85)
                .collect();
            poly(&ring, true);
            poly(
                &[
                    vec2(0.3, -0.3),
                    vec2(0.12, 0.12),
                    vec2(-0.3, 0.3),
                    vec2(-0.12, -0.12),
                ],
                true,
            );
        }
        Icon::Gear => {
            // A cog: eight teeth round a body, and a round hole.
            const TEETH: usize = 8;
            let slice = TAU / TEETH as f32;
            let at = |angle: f32, radius: f32| Vec2::angled(angle) * radius;
            let mut outline: Vec<Vec2> = Vec::new();
            for k in 0..TEETH {
                let a = k as f32 * slice;
                outline.push(at(a - 0.5 * slice, 0.58));
                outline.push(at(a - 0.30 * slice, 0.58));
                outline.push(at(a - 0.17 * slice, 0.82));
                outline.push(at(a + 0.17 * slice, 0.82));
                outline.push(at(a + 0.30 * slice, 0.58));
            }
            poly(&outline, true);
            painter.circle_stroke(c, 0.24 * s, stroke);
        }
        Icon::Info => {
            painter.circle_stroke(c, 0.78 * s, stroke);
            line(vec2(0.0, -0.1), vec2(0.0, 0.42));
            painter.circle_filled(c + vec2(0.0, -0.38) * s, stroke.width * 0.8, color);
        }
        Icon::Folder => poly(
            &[
                vec2(-0.8, -0.55),
                vec2(-0.25, -0.55),
                vec2(-0.1, -0.35),
                vec2(0.8, -0.35),
                vec2(0.8, 0.6),
                vec2(-0.8, 0.6),
            ],
            true,
        ),
        Icon::Document => {
            poly(
                &[
                    vec2(-0.55, -0.8),
                    vec2(0.25, -0.8),
                    vec2(0.6, -0.45),
                    vec2(0.6, 0.8),
                    vec2(-0.55, 0.8),
                ],
                true,
            );
            for y in [-0.15, 0.15, 0.45] {
                line(vec2(-0.3, y), vec2(0.35, y));
            }
        }
        Icon::Plus => {
            line(vec2(-0.7, 0.0), vec2(0.7, 0.0));
            line(vec2(0.0, -0.7), vec2(0.0, 0.7));
        }
        Icon::Trash => {
            line(vec2(-0.75, -0.55), vec2(0.75, -0.55));
            poly(
                &[
                    vec2(-0.25, -0.55),
                    vec2(-0.2, -0.78),
                    vec2(0.2, -0.78),
                    vec2(0.25, -0.55),
                ],
                false,
            );
            poly(
                &[
                    vec2(-0.55, -0.55),
                    vec2(-0.45, 0.8),
                    vec2(0.45, 0.8),
                    vec2(0.55, -0.55),
                ],
                false,
            );
        }
        Icon::Check => poly(
            &[vec2(-0.65, 0.0), vec2(-0.2, 0.48), vec2(0.7, -0.5)],
            false,
        ),
        Icon::ChevronDown => poly(
            &[vec2(-0.55, -0.2), vec2(0.0, 0.32), vec2(0.55, -0.2)],
            false,
        ),
        Icon::ChevronLeft => poly(
            &[vec2(0.2, -0.55), vec2(-0.32, 0.0), vec2(0.2, 0.55)],
            false,
        ),
        Icon::Close => {
            line(vec2(-0.55, -0.55), vec2(0.55, 0.55));
            line(vec2(-0.55, 0.55), vec2(0.55, -0.55));
        }
        Icon::Copy => {
            poly(
                &[
                    vec2(-0.3, -0.3),
                    vec2(0.75, -0.3),
                    vec2(0.75, 0.75),
                    vec2(-0.3, 0.75),
                ],
                true,
            );
            poly(
                &[vec2(-0.75, 0.3), vec2(-0.75, -0.75), vec2(0.3, -0.75)],
                false,
            );
        }
        Icon::Refresh => {
            let tip = vec2(0.72, 0.0);
            let arc: Vec<Vec2> = (0..=20)
                .map(|i| Vec2::angled((0.16 + 0.84 * i as f32 / 20.0) * TAU) * 0.72)
                .collect();
            poly(&arc, false);
            poly(&[vec2(0.40, -0.30), tip, vec2(0.98, -0.33)], false);
        }
        Icon::External => {
            poly(&[vec2(0.1, -0.7), vec2(0.7, -0.7), vec2(0.7, -0.1)], false);
            line(vec2(0.7, -0.7), vec2(-0.05, 0.05));
            poly(
                &[
                    vec2(0.35, 0.2),
                    vec2(0.35, 0.7),
                    vec2(-0.7, 0.7),
                    vec2(-0.7, -0.35),
                    vec2(-0.2, -0.35),
                ],
                false,
            );
        }
        Icon::Image => {
            let frame = Rect::from_center_size(c, vec2(1.6, 1.2) * s);
            painter.rect_stroke(frame, 2.0, stroke, eframe::egui::StrokeKind::Middle);
            poly(
                &[
                    vec2(-0.6, 0.45),
                    vec2(-0.15, -0.1),
                    vec2(0.15, 0.2),
                    vec2(0.35, 0.0),
                    vec2(0.65, 0.45),
                ],
                false,
            );
            painter.circle_filled(c + vec2(0.4, -0.3) * s, 0.13 * s, color);
        }
        Icon::Share | Icon::Import => {
            let tray = [
                vec2(-0.75, 0.05),
                vec2(-0.75, 0.75),
                vec2(0.75, 0.75),
                vec2(0.75, 0.05),
            ];
            poly(&tray, false);
            line(vec2(0.0, -0.8), vec2(0.0, 0.35));
            let (tip, wing) = if icon == Icon::Share {
                (-0.8, -0.45)
            } else {
                (0.35, 0.0)
            };
            poly(
                &[vec2(-0.38, wing), vec2(0.0, tip), vec2(0.38, wing)],
                false,
            );
        }
        Icon::Stop => {
            let r = Rect::from_center_size(c, vec2(1.1, 1.1) * s);
            painter.rect_filled(r, 2.0, color);
        }
        Icon::Server => {
            for y in [-0.4, 0.4] {
                let at = c + vec2(0.0, y) * s;
                let body = Rect::from_center_size(at, vec2(1.5, 0.6) * s);
                painter.rect_stroke(body, s * 0.16, stroke, eframe::egui::StrokeKind::Middle);
                painter.circle_filled(at + vec2(-0.48, 0.0) * s, s * 0.09, color);
                line(vec2(0.12, y), vec2(0.5, y));
            }
        }
        Icon::Cube => {
            let (top, left, right) = (vec2(0.0, -0.8), vec2(-0.72, -0.4), vec2(0.72, -0.4));
            let middle = vec2(0.0, 0.0);
            poly(
                &[
                    top,
                    right,
                    right + vec2(0.0, 0.82),
                    middle + vec2(0.0, 0.82),
                    left + vec2(0.0, 0.82),
                    left,
                ],
                true,
            );
            line(left, middle);
            line(right, middle);
            line(middle, middle + vec2(0.0, 0.82));
        }
        Icon::Lock | Icon::Unlock => {
            let body = Rect::from_min_max(c + vec2(-0.6, -0.05) * s, c + vec2(0.6, 0.8) * s);
            painter.rect_filled(body, 2.0, color);
            // Shackle: a flat-bottomed arch; open = right leg lifted clear of the body.
            let right_leg = if icon == Icon::Lock { -0.05 } else { -0.35 };
            let mut pts = vec![vec2(-0.38, -0.05), vec2(-0.38, -0.45)];
            pts.extend((0..=8).map(|i| {
                let a = std::f32::consts::PI * (1.0 + i as f32 / 8.0);
                vec2(a.cos() * 0.38, -0.45 + a.sin() * 0.38)
            }));
            pts.push(vec2(0.38, right_leg));
            poly(&pts, false);
        }
    }
}
