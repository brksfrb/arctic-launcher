package com.arcticlauncher.legacy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LegacyWindowedPacingTest {
	private static final class FakeHost implements LegacyWindowedPacing.Host {
		boolean visible = true;
		boolean fullscreen;
		boolean vsync;
		boolean flushOk = true;
		final List<Integer> intervals = new ArrayList<>();
		int flushes;
		int finishes;
		long now;
		final List<String> logs = new ArrayList<>();

		@Override public boolean visible() { return visible; }
		@Override public boolean fullscreen() { return fullscreen; }
		@Override public boolean vsyncOption() { return vsync; }
		@Override public void setSwapInterval(int interval) { intervals.add(interval); }
		@Override public void finish() { finishes++; }
		@Override public boolean dwmFlush() { flushes++; return flushOk; }
		@Override public long nanoTime() { return now; }
		@Override public void log(String message) { logs.add(message); }
	}

	@Test
	void modeIsOffByDefaultAndOutsideWindows() {
		assertEquals(LegacyWindowedPacing.Mode.OFF, LegacyWindowedPacing.Mode.parse("dwm", false));
		assertEquals(LegacyWindowedPacing.Mode.OFF, LegacyWindowedPacing.Mode.parse(null, true));
		assertEquals(LegacyWindowedPacing.Mode.OFF, LegacyWindowedPacing.Mode.parse("", true));
		assertEquals(LegacyWindowedPacing.Mode.OFF, LegacyWindowedPacing.Mode.parse("on", true));
		assertEquals(LegacyWindowedPacing.Mode.DWM, LegacyWindowedPacing.Mode.parse("DWM", true));
		assertEquals(LegacyWindowedPacing.Mode.FINISH, LegacyWindowedPacing.Mode.parse("Finish", true));
		assertEquals(LegacyWindowedPacing.Mode.OFF, LegacyWindowedPacing.Mode.parse("off", true));
	}

	@Test
	void windowedFramesWaitForTheCompositorWithSwapIntervalZero() {
		FakeHost host = new FakeHost();
		host.vsync = true;
		LegacyWindowedPacing pacing = new LegacyWindowedPacing(LegacyWindowedPacing.Mode.DWM, host, false);
		for (int i = 0; i < 5; i++) {
			pacing.frame();
		}
		assertEquals(5, host.flushes);
		assertEquals(java.util.Arrays.asList(0), host.intervals, "interval set once, not every frame");
	}

	@Test
	void fullscreenIsLeftAloneAndGetsThePlayersVsyncBack() {
		FakeHost host = new FakeHost();
		host.vsync = true;
		LegacyWindowedPacing pacing = new LegacyWindowedPacing(LegacyWindowedPacing.Mode.DWM, host, false);
		pacing.frame();
		host.fullscreen = true;
		pacing.frame();
		pacing.frame();
		assertEquals(1, host.flushes, "no DwmFlush in exclusive fullscreen");
		assertEquals(java.util.Arrays.asList(0, 1), host.intervals);
		host.fullscreen = false;
		pacing.frame();
		assertEquals(java.util.Arrays.asList(0, 1, 0), host.intervals);
		assertEquals(2, host.flushes);
	}

	@Test
	void vanillaResettingVsyncIsUndoneInAWindow() {
		FakeHost host = new FakeHost();
		LegacyWindowedPacing pacing = new LegacyWindowedPacing(LegacyWindowedPacing.Mode.DWM, host, false);
		pacing.frame();
		// Toggling VSync in the options: vanilla calls Display.setVSyncEnabled(true) during the tick.
		host.vsync = true;
		pacing.frame();
		assertEquals(java.util.Arrays.asList(0, 0), host.intervals);
	}

	@Test
	void minimizedWindowIsNotPaced() {
		FakeHost host = new FakeHost();
		host.visible = false;
		new LegacyWindowedPacing(LegacyWindowedPacing.Mode.DWM, host, false).frame();
		assertEquals(0, host.flushes);
	}

	@Test
	void failingDwmFlushTurnsPacingOffAndRestoresVsync() {
		FakeHost host = new FakeHost();
		host.vsync = true;
		host.flushOk = false;
		LegacyWindowedPacing pacing = new LegacyWindowedPacing(LegacyWindowedPacing.Mode.DWM, host, false);
		for (int i = 0; i < 10; i++) {
			pacing.frame();
		}
		assertEquals(LegacyWindowedPacing.MAX_FAILURES, host.flushes);
		assertFalse(pacing.dwmPacing());
		assertEquals(java.util.Arrays.asList(0, 1), host.intervals);
		assertEquals(1, host.logs.size());
	}

	@Test
	void finishModeKeepsVsyncAndDoesNotFlush() {
		FakeHost host = new FakeHost();
		LegacyWindowedPacing pacing = new LegacyWindowedPacing(LegacyWindowedPacing.Mode.FINISH, host, false);
		pacing.frame();
		pacing.frame();
		assertEquals(2, host.finishes);
		assertEquals(0, host.flushes);
		assertEquals(java.util.Arrays.asList(0), host.intervals);
	}

	@Test
	void statsReportSpreadEveryPeriod() {
		FakeHost host = new FakeHost();
		LegacyWindowedPacing pacing = new LegacyWindowedPacing(LegacyWindowedPacing.Mode.DWM, host, true);
		long step = 6_944_444L; // 144 Hz
		for (int i = 0; i <= 1500; i++) {
			host.now = i * step + (i == 700 ? step : 0);
			pacing.frame();
		}
		assertEquals(1, host.logs.size(), host.logs.toString());
		assertTrue(host.logs.get(0).contains("long(>1.5x median)="), host.logs.get(0));
	}

	@Test
	void summaryNumbers() {
		String line = LegacyWindowedPacing.Stats.summary(new long[] {10_000_000, 10_000_000, 10_000_000, 30_000_000});
		assertEquals("frames=4 mean=15.00ms sd=8.66ms p99=30.00ms long(>1.5x median)=1", line);
	}
}
