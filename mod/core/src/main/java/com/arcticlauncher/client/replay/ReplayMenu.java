package com.arcticlauncher.client.replay;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.Widget;
import java.io.File;
import java.util.List;

import com.arcticlauncher.client.Lang;
/**
 * Esc while watching: the controls at the bottom (the world stays in view).
 * Click or drag the timeline to jump; pick the camera; build a camera path
 * from keyframes; export a video; leave.
 */
public final class ReplayMenu extends Page {
	private static final int MAX_W = 660;
	private static final int ROW = 18;
	private static final int GAP = 4;
	private static final int PAD = 8;
	private static final int FPS = 30;
	private static final int FOLLOW_W = 120;

	private boolean choosingPlayer;
	/** The clip to export once FFmpeg is there (-1: nearest now). */
	private int clipMoment = -1;
	private boolean needsFfmpeg;
	/** What to export once FFmpeg is there. */
	private Runnable afterFfmpeg;
	private int px;
	private int py;
	private int pw;
	private int ph;

	@Override
	public boolean pausesGame() {
		return false;
	}

	@Override
	public boolean dimWorld() {
		return false;
	}

	@Override
	public boolean ownBackground() {
		return false;
	}

	private static ReplayViewer v() {
		return Replays.viewer();
	}

	@Override
	protected void build() {
		ReplayViewer v = v();
		if (v == null) {
			return;
		}
		pw = Math.min(MAX_W, width - 20);
		ph = PAD + 12 + 14 + ROW * 3 + GAP * 2 + PAD;
		px = (width - pw) / 2;
		py = height - ph - 10;
		int tx0 = px + PAD;
		int tx1 = px + pw - PAD;
		int availW = tx1 - tx0;
		add(new Timeline()).bounds(tx0, py + PAD + 12, availW, 14);

		int y = py + PAD + 12 + 14 + 2;
		Row row = new Row(tx0, y, availW);
		row.add("−5s", 30, () -> v.jump(-ReplayViewer.SHORT_JUMP));
		row.add(v.paused() ? Lang.t("replay.play") : Lang.t("replay.pause"), 44, () -> {
			v.togglePause();
			rebuild();
		}).primary();
		row.add("+5s", 30, () -> v.jump(ReplayViewer.SHORT_JUMP));
		row.add(Lang.t("replay.slower"), 44, v::slower);
		row.add(Lang.t("replay.faster"), 44, v::faster);
		row.gap();
		row.add(Lang.t("replay.free"), 34, () -> mode(ReplayViewer.Mode.FREE)).selected(v.mode() == ReplayViewer.Mode.FREE);
		row.add(Lang.t("replay.fixed"), 38, () -> mode(ReplayViewer.Mode.FIXED)).selected(v.mode() == ReplayViewer.Mode.FIXED);
		row.add(Lang.t("replay.first_person"), 66, () -> mode(ReplayViewer.Mode.FIRST_PERSON)).selected(v.mode() == ReplayViewer.Mode.FIRST_PERSON);
		row.add(Lang.t("replay.follow"), 50, () -> {
			choosingPlayer = !choosingPlayer;
			rebuild();
		}).selected(v.mode() == ReplayViewer.Mode.FOLLOW || choosingPlayer);
		row.finish();

		y += ROW + GAP;
		row = new Row(tx0, y, availW);
		row.add("<", 18, () -> v.jumpKeyframe(-1)).enabled(!v.keyframes().isEmpty());
		row.add(Lang.t("replay.keyframe"), 54, () -> {
			v.addKeyframe();
			rebuild();
		});
		row.add(">", 18, () -> v.jumpKeyframe(1)).enabled(!v.keyframes().isEmpty());
		String interpKey = Keyframe.HOLD.equals(v.keyframeInterp()) ? "replay.interp_hold"
				: Keyframe.LINEAR.equals(v.keyframeInterp()) ? "replay.interp_linear" : "replay.interp_smooth";
		row.add(Lang.t(interpKey), 46, () -> {
			v.cycleKeyframeInterp();
			rebuild();
		});
		row.add(Lang.t("replay.remove"), 46, () -> {
			v.removeKeyframe();
			rebuild();
		}).enabled(!v.keyframes().isEmpty());
		row.add(Lang.t("replay.play_path"), 56, () -> {
			v.playPath();
			close();
		}).enabled(v.canPlayPath());
		row.finish();

		y += ROW + GAP;
		row = new Row(tx0, y, availW);
		row.add(Lang.t("replay.export_path"), 68, () -> exportPath()).enabled(v.canPlayPath());
		row.add(Lang.t("replay.export_clip"), 64, () -> exportClip()).enabled(!v.moments().isEmpty() || v.duration() > 0);
		row.spacer();
		row.add(Lang.t("replay.options"), 48, () -> ArcticClient.platform().action(com.arcticlauncher.client.MenuAction.OPTIONS));
		row.add(Lang.t("replay.leave_2"), 46, () -> {
			close();
			Replays.stopWatching();
		});
		row.finish();

		if (choosingPlayer) {
			buildPlayers(v);
		}
		if (needsFfmpeg) {
			buildFfmpeg();
		}
	}

	private void buildPlayers(ReplayViewer v) {
		List<Object[]> players = v.followable();
		int x = px + pw - PAD - FOLLOW_W;
		int y = py - 6;
		int shown = Math.min(players.size(), 8);
		for (int i = 0; i < shown; i++) {
			final Object[] p = players.get(i);
			y -= ROW;
			add(new Button((String) p[1], () -> {
				v.follow((Integer) p[0], (String) p[1]);
				choosingPlayer = false;
				close();
			})).bounds(x, y, FOLLOW_W, ROW - 2);
		}
		if (players.isEmpty()) {
			y -= ROW;
			add(new Button(Lang.t("replay.nobody_to_follow_here"), () -> {})).enabled(false).bounds(x, y, FOLLOW_W, ROW - 2);
		}
	}

	private void buildFfmpeg() {
		Ffmpeg f = Replays.ffmpeg();
		int w = 220;
		int x = (width - w) / 2;
		int y = py - 50;
		String state = f.state();
		if ("downloading".equals(state)) {
			add(new Button(Lang.t("replay.downloading") + Math.round(f.progress() * 100) + "%", () -> {})).enabled(false).bounds(x, y + 22, w, ROW);
		} else if ("unavailable".equals(state)) {
			add(new Button(Lang.t("replay.open_arctic_launcher_to_add_ffmpeg"), () -> {})).enabled(false).bounds(x, y + 22, w, ROW);
		} else {
			add(new Button(Lang.t("replay.download_ffmpeg_about_90_mb"), f::download)).primary().bounds(x, y + 22, w, ROW);
		}
	}

	private void mode(ReplayViewer.Mode m) {
		v().setMode(m);
		choosingPlayer = false;
		rebuild();
	}

	@Override
	public void tick() {
		if (Replays.viewer() == null) {
			close();
			return;
		}
		if (needsFfmpeg) {
			File exe = Replays.ffmpeg().get();
			if (exe != null) {
				needsFfmpeg = false;
				Runnable next = afterFfmpeg;
				afterFfmpeg = null;
				if (next != null) {
					next.run();
				}
				return;
			}
			rebuild();
		}
	}

	private void exportPath() {
		withFfmpeg(this::exportPath, exe -> {
			ReplayViewer v = v();
			CameraPath p = new CameraPath(v.keyframes());
			start(v, job(exe, output(v, "path"), p.start(), p.end()), ReplayViewer.Mode.PATH);
		});
	}

	/** A 2D clip: the moment nearest now, as the recording player saw it. */
	private void exportClip() {
		withFfmpeg(this::exportClip, exe -> {
			ReplayViewer v = v();
			close();
			clip(v, exe, clipMoment >= 0 ? clipMoment : nearestMoment(v));
		});
	}

	/**
	 * A 2D clip ending at {@code moment} (-1: the one nearest now), first
	 * FFmpeg if it's missing (the menu opens to fetch it).
	 */
	public static void exportClip(ReplayViewer v, int moment) {
		File exe = Replays.ffmpeg().get();
		if (exe != null) {
			clip(v, exe, moment >= 0 ? moment : nearestMoment(v));
			return;
		}
		ReplayMenu menu = new ReplayMenu();
		menu.clipMoment = moment;
		menu.needsFfmpeg = true;
		menu.afterFfmpeg = menu::exportClip;
		ArcticClient.platform().openPage(menu);
	}

	private static void clip(ReplayViewer v, File exe, int end) {
		int from = Math.max(0, end - v.clipSeconds() * 1000);
		ReplayViewer.Mode cam = v.mode() == ReplayViewer.Mode.FIXED
				? ReplayViewer.Mode.FIXED : ReplayViewer.Mode.FIRST_PERSON;
		String label = (cam == ReplayViewer.Mode.FIXED ? "fixed " : "clip ") + Replays.clock(end).replace(':', '.');
		v.export(job(exe, output(v, label), from, end), cam);
	}

	private static int nearestMoment(ReplayViewer v) {
		int best = -1;
		for (int m : v.moments()) {
			if (best < 0 || Math.abs(m - v.time()) < Math.abs(best - v.time())) {
				best = m;
			}
		}
		if (best < 0) {
			best = (int) Math.min(v.duration(), v.time() + v.clipSeconds() * 1000);
		}
		return best;
	}

	private void start(ReplayViewer v, VideoExport job, ReplayViewer.Mode camera) {
		close();
		v.export(job, camera);
	}

	private interface WithExe {
		void run(File exe);
	}

	private void withFfmpeg(Runnable retry, WithExe then) {
		File exe = Replays.ffmpeg().get();
		if (exe != null) {
			then.run(exe);
			return;
		}
		needsFfmpeg = true;
		afterFfmpeg = retry;
		rebuild();
	}

	private static File output(ReplayViewer v, String what) {
		return new File(Replays.videoFolder(), v.name() + " " + what + ".mp4");
	}

	/** An export whose end (from FFmpeg's thread) says how it went. */
	private static VideoExport job(File exe, final File out, int from, int to) {
		final VideoExport[] made = new VideoExport[1];
		com.arcticlauncher.client.config.ClientConfig c = ArcticClient.config();
		int fps = c != null && c.replayVideoFps >= 60 ? 60 : FPS;
		made[0] = new VideoExport(exe, out, from, to, fps, () -> {
			VideoExport j = made[0];
			if (j.cancelled()) {
				Notices.post(Lang.t("replay.export_cancelled"), out.getName());
			} else if (j.error() != null) {
				Notices.post(Lang.t("replay.video_not_saved"), j.error());
			} else {
				Notices.post(Lang.t("replay.video_saved"), out.getName() + Lang.t("replay.in_replay_videos"));
			}
		});
		return made[0];
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		ReplayViewer v = v();
		if (v == null) {
			return;
		}
		Skin.panel(g, s, px, py, px + pw, py + ph);
		String clock = (v.paused() ? "❚❚  " : "▶  ") + Replays.clock(v.time() - v.start()) + " / " + Replays.clock(v.duration() - v.start())
				+ "   " + ReplayHud.trimSpeed(v.speed()) + "×";
		g.text(clock, px + PAD, py + PAD, s.text, false);
		String name = Draw.fit(g, v.name(), pw / 2 - PAD, px + pw - PAD - pw / 2, py + PAD);
		g.text(name, px + pw - PAD - g.textWidth(name), py + PAD, s.muted, false);
		if (needsFfmpeg) {
			int w = 240;
			int x = (width - w) / 2;
			int y = py - 56;
			Skin.panel(g, s, x, y, x + w, y + 48);
			Draw.centered(g, Lang.t("replay.video_export_uses_ffmpeg_downloaded_once"), width / 2, y + 7, s.text, false);
			String err = Replays.ffmpeg().error();
			if (err != null) {
				Draw.centered(g, Draw.fit(g, err, w - 10, x, y), width / 2, y + 44, 0xFFF87171, false);
			}
		}
	}

	/** Buttons laid out left to right, auto-shrinking proportionally if the panel is narrow. */
	private final class Row {
		private final int x0;
		private final int y;
		private final int maxW;
		private final java.util.ArrayList<Object[]> items = new java.util.ArrayList<>();

		Row(int x, int y, int w) {
			this.x0 = x;
			this.y = y;
			this.maxW = w;
		}

		Button add(String label, int w, Runnable action) {
			Button b = ReplayMenu.this.add(new Button(label, action));
			items.add(new Object[] { b, w });
			return b;
		}

		void gap() {
			items.add(new Object[] { null, GAP * 2 });
		}

		/** Flexible spacer that pushes trailing buttons (Options, Leave) to the right edge. */
		void spacer() {
			items.add(new Object[] { "spacer", 0 });
		}

		void finish() {
			int btnSum = 0;
			int fixedGap = 0;
			int btnCount = 0;
			boolean hasSpacer = false;
			for (Object[] it : items) {
				if (it[0] instanceof Button) {
					btnSum += (Integer) it[1];
					btnCount++;
				} else if ("spacer".equals(it[0])) {
					hasSpacer = true;
				} else {
					fixedGap += (Integer) it[1];
				}
			}
			int betweenGaps = Math.max(0, btnCount - 1) * GAP;
			int totalNeeded = btnSum + fixedGap + betweenGaps;
			double scale = totalNeeded > maxW && btnSum > 0
					? Math.max(0.45, (double) (maxW - betweenGaps - Math.min(fixedGap, 8)) / btnSum)
					: 1.0;
			int extra = hasSpacer && totalNeeded < maxW ? maxW - totalNeeded : 0;
			int x = x0;
			for (Object[] it : items) {
				if (it[0] instanceof Button) {
					Button b = (Button) it[0];
					int bw = Math.max(14, (int) Math.round((Integer) it[1] * scale));
					if (x + bw > x0 + maxW) {
						bw = Math.max(14, x0 + maxW - x);
					}
					b.bounds(x, y, bw, ROW);
					x += bw + GAP;
				} else if ("spacer".equals(it[0])) {
					x += extra;
				} else {
					x += scale < 1.0 ? GAP : (Integer) it[1];
				}
			}
		}
	}

	/** The timeline: hover shows the time; click or drag, then let go to jump there. */
	private final class Timeline extends Widget {
		private double dragMs = -1;

		private double msAt(double mx) {
			ReplayViewer v = v();
			double f = Math.max(0, Math.min(1, (mx - x) / Math.max(1, w)));
			return v.start() + f * (v.duration() - v.start());
		}

		@Override
		protected void draw(Gfx g, Style s, int mx, int my, float dt) {
			ReplayViewer v = v();
			if (v == null) {
				return;
			}
			double hover = dragMs >= 0 ? dragMs : contains(mx, my) ? msAt(mx) : -1;
			ReplayHud.track(g, s, v, x, y + (h - ReplayHud.TRACK_H) / 2, x + w, hover);
		}

		@Override
		public boolean click(double mx, double my, int button) {
			dragMs = msAt(mx);
			return true;
		}

		@Override
		public boolean drag(double mx, double my, int button) {
			dragMs = msAt(mx);
			return true;
		}

		@Override
		public void release(double mx, double my, int button) {
			ReplayViewer v = v();
			if (v != null && dragMs >= 0) {
				v.seek(msAt(mx));
			}
			dragMs = -1;
		}
	}

	@Override
	public void close() {
		ArcticClient.platform().closePage();
	}
}
