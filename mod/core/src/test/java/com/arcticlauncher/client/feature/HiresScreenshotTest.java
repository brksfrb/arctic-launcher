package com.arcticlauncher.client.feature;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.feature.HiresScreenshot.Controller;
import com.arcticlauncher.client.feature.HiresScreenshot.Plan;
import com.arcticlauncher.client.feature.HiresScreenshot.Resolution;
import com.arcticlauncher.client.feature.HiresScreenshot.State;
import org.junit.jupiter.api.Test;

class HiresScreenshotTest {
	@Test
	void presetsHaveTheirSizesAndFourKIsTheDefault() {
		assertEquals(4, Resolution.values().length);
		assertEquals(1920, Resolution.P1080.width());
		assertEquals(1080, Resolution.P1080.height());
		assertEquals(2560, Resolution.P1440.width());
		assertEquals(1440, Resolution.P1440.height());
		assertEquals(3840, Resolution.P4K.width());
		assertEquals(2160, Resolution.P4K.height());
		assertEquals(7680, Resolution.P8K.width());
		assertEquals(4320, Resolution.P8K.height());
		assertSame(Resolution.P4K, Resolution.DEFAULT);
		assertSame(Resolution.P4K, Resolution.parse(new com.arcticlauncher.client.config.ClientConfig().hiresScreenshotResolution));
	}

	@Test
	void presetsParseAndSerializeThroughTheirIds() {
		for (Resolution r : Resolution.values()) {
			assertSame(r, Resolution.parse(r.id()));
		}
		assertEquals("1080p", Resolution.P1080.id());
		assertEquals("4k", Resolution.P4K.id());
		assertSame(Resolution.P8K, Resolution.parse(" 8K "));
		assertSame(Resolution.P1440, Resolution.parse("P1440"));
		assertSame(Resolution.P4K, Resolution.parse(null));
		assertSame(Resolution.P4K, Resolution.parse(""));
		assertSame(Resolution.P4K, Resolution.parse("16k"));
	}

	@Test
	void configSavesAndLoadsTheSettingsAndRepairsBadOnes(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
		com.arcticlauncher.client.config.ClientConfig fresh = com.arcticlauncher.client.config.ClientConfig.load(dir.toFile());
		assertEquals("key.keyboard.unknown", fresh.hiresScreenshotKey);
		assertEquals("4k", fresh.hiresScreenshotResolution);
		assertFalse(fresh.hiresScreenshotHideHud);
		fresh.hiresScreenshotKey = "key.keyboard.f4";
		fresh.hiresScreenshotResolution = "8k";
		fresh.hiresScreenshotHideHud = true;
		assertNull(fresh.save());
		com.arcticlauncher.client.config.ClientConfig again = com.arcticlauncher.client.config.ClientConfig.load(dir.toFile());
		assertEquals("key.keyboard.f4", again.hiresScreenshotKey);
		assertEquals("8k", again.hiresScreenshotResolution);
		assertTrue(again.hiresScreenshotHideHud);
		java.nio.file.Files.write(dir.resolve("arctic.json"),
				"{\"hiresScreenshotKey\":null,\"hiresScreenshotResolution\":\"garbage\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		com.arcticlauncher.client.config.ClientConfig bad = com.arcticlauncher.client.config.ClientConfig.load(dir.toFile());
		assertEquals("key.keyboard.unknown", bad.hiresScreenshotKey);
		assertEquals("4k", bad.hiresScreenshotResolution);
	}

	@Test
	void exactFitKeepsThePresetOnA16By9Window() {
		Plan plan = HiresScreenshot.plan(Resolution.P4K, 1920, 1080, 16384, false);
		assertEquals(3840, plan.width);
		assertEquals(2160, plan.height);
		assertFalse(plan.clamped);
		assertFalse(plan.shaderCapped);
		Plan exact = HiresScreenshot.plan(Resolution.P4K, 1920, 1080, 3840, false);
		assertEquals(3840, exact.width);
		assertFalse(exact.clamped, "a limit equal to the size is no clamp");
	}

	@Test
	void aSmallerLimitScalesBothEdgesTogether() {
		Plan plan = HiresScreenshot.plan(Resolution.P8K, 1920, 1080, 4096, false);
		assertEquals(4096, plan.width);
		assertEquals(2304, plan.height);
		assertTrue(plan.clamped);
		assertEquals(16.0 / 9.0, (double) plan.width / plan.height, 0.001);
		int[] fit = HiresScreenshot.fit(7680, 4320, 4096);
		assertArrayEquals(new int[] {4096, 2304}, fit);
		assertArrayEquals(new int[] {1920, 1080}, HiresScreenshot.fit(1920, 1080, 0), "unknown limit leaves the size");
		assertArrayEquals(new int[] {1920, 1080}, HiresScreenshot.fit(1920, 1080, 4096));
		assertArrayEquals(new int[] {1000, 1}, HiresScreenshot.fit(100000, 100, 1000), "an edge never drops below 1");
	}

	@Test
	void theWindowsShapeIsKeptForOddAndPortraitWindows() {
		Plan wide = HiresScreenshot.plan(Resolution.P4K, 3440, 1440, 16384, false);
		assertEquals(3840, wide.width);
		assertEquals(1607, wide.height);
		Plan odd = HiresScreenshot.plan(Resolution.P1080, 1001, 777, 16384, false);
		assertEquals(1920, odd.width);
		assertEquals(Math.round(1920.0 * 777 / 1001), odd.height);
		Plan tall = HiresScreenshot.plan(Resolution.P4K, 600, 1000, 16384, false);
		assertEquals(3840, tall.height, "the longest edge is the preset's width");
		assertEquals(2304, tall.width);
		Plan unknownWindow = HiresScreenshot.plan(Resolution.P1440, 0, 0, 0, false);
		assertEquals(2560, unknownWindow.width);
		assertEquals(1440, unknownWindow.height);
		Plan tiny = HiresScreenshot.plan(Resolution.P4K, 100000, 1, 3840, false);
		assertEquals(3840, tiny.width);
		assertEquals(1, tiny.height);
	}

	@Test
	void aShaderPackCapsTheLongestEdgeAtFourK() {
		Plan plan = HiresScreenshot.plan(Resolution.P8K, 1920, 1080, 16384, true);
		assertEquals(3840, plan.width);
		assertEquals(2160, plan.height);
		assertTrue(plan.shaderCapped);
		assertFalse(plan.clamped);
		Plan fine = HiresScreenshot.plan(Resolution.P1440, 1920, 1080, 16384, true);
		assertEquals(2560, fine.width);
		assertFalse(fine.shaderCapped);
		Plan both = HiresScreenshot.plan(Resolution.P8K, 1920, 1080, 2048, true);
		assertEquals(2048, both.width);
		assertTrue(both.shaderCapped);
		assertTrue(both.clamped);
	}

	@Test
	void aCaptureGoesIdleRequestedCapturingSavingIdle() {
		Controller c = new Controller();
		assertEquals(State.IDLE, c.state());
		assertTrue(c.request(true, false, true));
		assertEquals(State.REQUESTED, c.state());
		assertTrue(c.begin());
		assertEquals(State.CAPTURING, c.state());
		assertTrue(c.captured(100));
		assertEquals(State.SAVING, c.state());
		assertTrue(c.busy());
		assertTrue(c.saved());
		assertEquals(State.IDLE, c.state());
		assertFalse(c.busy());
	}

	@Test
	void aPressWhileBusyIsIgnoredAtEveryStage() {
		Controller c = new Controller();
		assertTrue(c.request(true, false, true));
		assertFalse(c.request(true, false, true), "requested");
		c.begin();
		assertFalse(c.request(true, false, true), "capturing");
		assertFalse(c.begin(), "begin only from requested");
		c.captured(0);
		assertFalse(c.request(true, false, true), "saving");
		assertEquals(State.SAVING, c.state());
		c.saved();
		assertTrue(c.request(true, false, true), "idle again");
	}

	@Test
	void noRequestOutsideAWorldWithAScreenOrWhereUnsupported() {
		Controller c = new Controller();
		assertFalse(c.request(false, false, true));
		assertFalse(c.request(true, true, true));
		assertFalse(c.request(true, false, false));
		assertEquals(State.IDLE, c.state());
		assertFalse(c.begin());
		assertFalse(c.captured(0));
		assertFalse(c.saved());
	}

	@Test
	void failureFromAnyStateResetsToIdleAndAllowsTheNextCapture() {
		Controller c = new Controller();
		c.request(true, false, true);
		c.begin();
		c.fail();
		assertEquals(State.IDLE, c.state());
		assertTrue(c.request(true, false, true));
		c.begin();
		c.captured(0);
		c.fail();
		assertEquals(State.IDLE, c.state());
		assertTrue(c.request(true, false, true));
		c.fail();
		assertEquals(State.IDLE, c.state());
	}

	@Test
	void aSaveThatNeverReportsBackTimesOut() {
		Controller c = new Controller();
		c.request(true, false, true);
		c.begin();
		c.captured(1_000);
		assertFalse(c.poll(1_000 + HiresScreenshot.SAVING_TIMEOUT_NANOS));
		assertEquals(State.SAVING, c.state());
		assertTrue(c.poll(1_001 + HiresScreenshot.SAVING_TIMEOUT_NANOS));
		assertEquals(State.IDLE, c.state());
		assertFalse(c.poll(Long.MAX_VALUE), "nothing to time out when idle");
	}

	@Test
	void aHeldKeyIsOnePress() {
		Controller c = new Controller();
		assertFalse(c.edge(false));
		assertTrue(c.edge(true));
		assertFalse(c.edge(true));
		assertFalse(c.edge(true));
		assertFalse(c.edge(false));
		assertTrue(c.edge(true));
	}

	@Test
	void aRequestThatNobodyPicksUpTimesOut() {
		Controller c = new Controller();
		assertTrue(c.request(true, false, true, 1_000));
		assertFalse(c.poll(1_000 + HiresScreenshot.REQUESTED_TIMEOUT_NANOS));
		assertEquals(State.REQUESTED, c.state());
		assertTrue(c.poll(1_001 + HiresScreenshot.REQUESTED_TIMEOUT_NANOS));
		assertEquals(State.IDLE, c.state());
	}

	@Test
	void aVersionCapLowersTheLongestEdgeAndIsReported() {
		Plan plan = HiresScreenshot.plan(Resolution.P8K, 1920, 1080, 0, false, 3840);
		assertEquals(3840, plan.width);
		assertEquals(2160, plan.height);
		assertTrue(plan.edgeCapped);
		assertFalse(HiresScreenshot.plan(Resolution.P1440, 1920, 1080, 0, false, 3840).edgeCapped);
	}

	/** A backend whose steps can be made to throw, recording what the game was told. */
	private static final class FakeBackend implements HiresScreenshot.Backend {
		Throwable captureError;
		Throwable readyError;
		boolean ready = true;
		int captures;
		final java.util.List<String> chat = new java.util.ArrayList<>();

		@Override public int maxTextureSize() { return 16384; }
		@Override public int windowWidth() { return 1920; }
		@Override public int windowHeight() { return 1080; }
		@Override public boolean shaderPackActive() { return false; }

		@Override
		public boolean ready() {
			if (readyError != null) {
				throw sneaky(readyError);
			}
			return ready;
		}

		@Override
		public void capture(int width, int height, boolean hideHud, Runnable renderFrame) {
			captures++;
			if (captureError != null) {
				throw sneaky(captureError);
			}
		}

		@Override public void chat(String message) { chat.add(message); }

		@SuppressWarnings("unchecked")
		private static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T {
			throw (T) t;
		}
	}

	@Test
	void aBackendThatThrowsResetsToIdleAndTellsThePlayer() {
		FakeBackend b = new FakeBackend();
		HiresScreenshot.backend(b);
		try {
			b.captureError = new HiresScreenshot.AllocationException("no framebuffer", new IllegalStateException("GL_OUT_OF_MEMORY"));
			assertTrue(HiresScreenshot.request(true, false));
			HiresScreenshot.frame(() -> {});
			assertEquals(State.IDLE, HiresScreenshot.state());
			assertEquals(java.util.Collections.singletonList(com.arcticlauncher.client.Lang.t("platform.hires_memory")), b.chat);

			b.chat.clear();
			b.captureError = new HiresScreenshot.AllocationException("heap", new OutOfMemoryError());
			assertTrue(HiresScreenshot.request(true, false));
			HiresScreenshot.frame(() -> {});
			assertEquals(State.IDLE, HiresScreenshot.state());
			assertEquals(java.util.Collections.singletonList(com.arcticlauncher.client.Lang.t("platform.hires_heap")), b.chat);

			b.chat.clear();
			b.captureError = new IllegalStateException("boom");
			assertTrue(HiresScreenshot.request(true, false));
			HiresScreenshot.frame(() -> {});
			assertEquals(State.IDLE, HiresScreenshot.state());
			assertEquals(java.util.Collections.singletonList(com.arcticlauncher.client.Lang.t("platform.hires_failed")), b.chat);

			b.chat.clear();
			b.captureError = null;
			b.readyError = new IllegalStateException("no world");
			assertTrue(HiresScreenshot.request(true, false), "the next press works after a failure");
			HiresScreenshot.frame(() -> {});
			assertEquals(State.IDLE, HiresScreenshot.state());
			assertEquals(java.util.Collections.singletonList(com.arcticlauncher.client.Lang.t("platform.hires_failed")), b.chat);
		} finally {
			HiresScreenshot.backend(null);
		}
	}

	@Test
	void aBackendThatIsNotReadyTakesNoFrameAndStaysQuiet() {
		FakeBackend b = new FakeBackend();
		b.ready = false;
		HiresScreenshot.backend(b);
		try {
			assertTrue(HiresScreenshot.request(true, false));
			HiresScreenshot.frame(() -> {});
			assertEquals(State.IDLE, HiresScreenshot.state());
			assertEquals(0, b.captures);
			assertTrue(b.chat.isEmpty());
		} finally {
			HiresScreenshot.backend(null);
		}
	}

	@Test
	void aSuccessfulCaptureWaitsForTheWriterBeforeGoingIdle() {
		FakeBackend b = new FakeBackend();
		HiresScreenshot.backend(b);
		try {
			assertTrue(HiresScreenshot.request(true, false));
			HiresScreenshot.frame(() -> {});
			assertEquals(State.SAVING, HiresScreenshot.state());
			assertFalse(HiresScreenshot.request(true, false), "one capture at a time");
			HiresScreenshot.saved();
			assertEquals(State.IDLE, HiresScreenshot.state());
			assertEquals(1, b.captures);
		} finally {
			HiresScreenshot.backend(null);
		}
	}
}
