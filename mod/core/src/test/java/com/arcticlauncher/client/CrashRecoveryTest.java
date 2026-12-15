package com.arcticlauncher.client;

import static org.junit.jupiter.api.Assertions.*;

import com.arcticlauncher.client.ui.CrashPage;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CrashRecoveryTest {
	private static final long NEVER = Long.MIN_VALUE;
	private static final long PLAYING = CrashRecovery.STARTUP_LOOPS;

	@Test void aCrashWhilePlayingIsRecoverable() {
		assertTrue(CrashRecovery.recoverable(new NullPointerException(), PLAYING, 0, NEVER));
		assertTrue(CrashRecovery.recoverable(new RuntimeException(new IllegalStateException()), PLAYING, 0, NEVER));
	}

	@Test void aCrashDuringStartupIsTheGames() {
		assertFalse(CrashRecovery.recoverable(new NullPointerException(), 0, 0, NEVER));
		assertFalse(CrashRecovery.recoverable(new NullPointerException(), PLAYING - 1, 0, NEVER));
	}

	@Test void jvmErrorsAreTheGamesEvenWrapped() {
		assertFalse(CrashRecovery.recoverable(new OutOfMemoryError(), PLAYING, 0, NEVER));
		assertFalse(CrashRecovery.recoverable(new RuntimeException(new OutOfMemoryError()), PLAYING, 0, NEVER));
		assertFalse(CrashRecovery.recoverable(new StackOverflowError(), PLAYING, 0, NEVER));
		assertFalse(CrashRecovery.recoverable(new NoClassDefFoundError(), PLAYING, 0, NEVER));
	}

	@Test void aSecondCrashSoonAfterIsTheGames() {
		assertFalse(CrashRecovery.recoverable(new NullPointerException(), PLAYING, 1_000 + CrashRecovery.REPEAT_MS - 1, 1_000));
		assertTrue(CrashRecovery.recoverable(new NullPointerException(), PLAYING, 1_000 + CrashRecovery.REPEAT_MS, 1_000));
	}

	@Test void theSummaryNamesTheInnermostCause() {
		String summary = CrashRecovery.summary(new RuntimeException("outer", new IllegalStateException("inner")));
		assertTrue(summary.startsWith("IllegalStateException: inner\n"), summary);
		assertTrue(summary.contains("CrashRecoveryTest.theSummaryNamesTheInnermostCause"), summary);
		assertEquals("NullPointerException", CrashRecovery.summary(new NullPointerException()).split("\n")[0]);
	}

	@Test void aLongMessageIsCutAndKeptOnOneLine() {
		StringBuilder huge = new StringBuilder();
		for (int i = 0; i < 100_000; i++) {
			huge.append(i % 50 == 49 ? '\n' : 'x');
		}
		String summary = CrashRecovery.summary(new IllegalStateException(huge.toString()));
		String[] lines = summary.split("\n");
		assertEquals(2, lines.length, "the message and where it was thrown");
		assertTrue(lines[0].length() <= "IllegalStateException: ".length() + CrashRecovery.MESSAGE_MAX + 3, "cut: " + lines[0].length());
		assertTrue(lines[0].endsWith("..."));
		assertEquals("a b c", CrashRecovery.shortMessage(" a\n\tb  c\n"));
		assertEquals("", CrashRecovery.shortMessage(null));
		// Never half of a character that takes two chars.
		StringBuilder emoji = new StringBuilder();
		for (int i = 0; i < CrashRecovery.MESSAGE_MAX; i++) {
			emoji.append(i == CrashRecovery.MESSAGE_MAX - 1 ? "\uD83D\uDE00" : "x");
		}
		String cut = CrashRecovery.shortMessage(emoji.toString());
		assertFalse(Character.isHighSurrogate(cut.charAt(cut.length() - 4)), cut);
	}

	// ---- The recovery itself, against a game that behaves like 26.2+ about its window surface ----

	/** The game's window surface: taken at the start of a frame, given back only by presenting it. */
	private static final class FakeSurface implements CrashRecovery.Surface {
		boolean acquired, blitted, submitted, renderPassOpen;
		int presented;

		@Override public boolean acquired() {
			return acquired;
		}

		@Override public void blit() {
			if (renderPassOpen) throw new IllegalStateException("Close the existing render pass before presenting with a command encoder");
			if (!acquired) throw new IllegalStateException("Cannot present to an unacquired surface");
			if (blitted) throw new IllegalStateException("Already blitted to this frame!");
			blitted = true;
		}

		@Override public void submit() {
			if (!blitted) throw new IllegalStateException("No surface copy to submit");
			submitted = true;
		}

		@Override public void present() {
			if (!acquired) throw new IllegalStateException("Cannot present to a surface if it isn't acquired");
			if (!blitted) throw new IllegalStateException("Must blit to surface before presenting!");
			if (!submitted) throw new IllegalStateException("Surface copy was never submitted");
			acquired = false;
			blitted = submitted = false;
			presented++;
		}

		/** The game's renderFrame: it does nothing at all while the surface is still acquired. */
		boolean renderFrame() {
			if (acquired) {
				return false;
			}
			acquired = true;
			blit();
			submit();
			present();
			return true;
		}
	}

	private final class FakeGame implements CrashRecovery.Game {
		final FakeSurface surface = new FakeSurface();
		final List<String> calls = new ArrayList<String>();
		boolean level, player;

		@Override public String writeReport(Throwable error) {
			calls.add("report");
			return "crash-test-client.txt";
		}

		@Override public void finishFrame() {
			calls.add("finishFrame");
			CrashRecovery.release(surface);
		}

		@Override public void leaveWorld() {
			calls.add("leaveWorld");
			// Leaving draws (the saving screen): only possible once the surface was given back.
			assertTrue(!level || surface.renderFrame(), "leaving the world can draw its frames");
			level = false;
			player = false;
		}

		@Override public void quit() {}
	}

	private Object previousPlatform;
	private Object opened;
	private FakeGame game;

	@BeforeEach void stub() throws Exception {
		previousPlatform = platformField().get(null);
		opened = null;
		game = new FakeGame();
		// The platform says what the adapters said before: "in a world" only with a level and a player.
		platformField().set(null, Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class}, (proxy, method, args) -> {
			if (method.getName().equals("inWorld")) return game.level && game.player;
			if (method.getName().equals("leaveWorld")) {
				game.leaveWorld();
				return null;
			}
			if (method.getName().equals("openPage")) {
				opened = args[0];
				return null;
			}
			Class<?> type = method.getReturnType();
			if (type == boolean.class) return false;
			if (type == int.class) return 0;
			if (type == long.class) return 0L;
			if (type == float.class) return 0f;
			if (type == double.class) return 0d;
			return type == String.class ? "" : null;
		}));
		CrashRecovery.reset();
		for (int i = 0; i < CrashRecovery.STARTUP_LOOPS; i++) {
			CrashRecovery.loopDone();
		}
	}

	@AfterEach void restore() throws Exception {
		platformField().set(null, previousPlatform);
		CrashRecovery.reset();
	}

	private static Field platformField() throws Exception {
		Field field = ArcticClient.class.getDeclaredField("platform");
		field.setAccessible(true);
		return field;
	}

	@Test void aCrashInTheMiddleOfAFrameGivesTheSurfaceBackSoThePageCanBeDrawn() {
		game.level = game.player = true;
		game.surface.acquired = true; // the frame took it, then crashed before presenting
		assertTrue(CrashRecovery.recover(new NullPointerException("render"), game));
		assertFalse(game.surface.acquired(), "the surface the crashed frame held is given back");
		assertEquals(java.util.Arrays.asList("report", "finishFrame", "leaveWorld"), game.calls);
		assertTrue(opened instanceof CrashPage);
		assertTrue(game.surface.renderFrame(), "the next frame (the crash page) is drawn");
	}

	@Test void aCrashAfterTheFramesOwnCopyStillGivesTheSurfaceBack() {
		game.surface.acquired = true;
		game.surface.blitted = true;
		assertTrue(CrashRecovery.recover(new NullPointerException(), game));
		assertFalse(game.surface.acquired());
		assertEquals(1, game.surface.presented);
	}

	@Test void aCrashOutsideAFrameLeavesTheSurfaceAlone() {
		assertTrue(CrashRecovery.recover(new NullPointerException("tick"), game));
		assertEquals(0, game.surface.presented);
		assertTrue(opened instanceof CrashPage);
	}

	@Test void aSurfaceThatCannotBeGivenBackMakesTheCrashTheGames() {
		game.surface.acquired = true;
		game.surface.renderPassOpen = true;
		assertFalse(CrashRecovery.recover(new NullPointerException(), game), "nothing swallowed");
		assertNull(opened);
	}

	@Test void aSecondCrashRightAfterARecoveredOneIsTheGames() {
		game.surface.acquired = true;
		assertTrue(CrashRecovery.recover(new NullPointerException(), game));
		// The page's own frame crashes: with the surface given back it gets that far, and the repeat rule ends it.
		assertTrue(game.surface.renderFrame());
		assertFalse(CrashRecovery.recover(new NullPointerException(), game));
	}

	@Test void aWorldWithoutAPlayerYetIsLeftToo() {
		game.level = true; // a crash while the world was being set up: a level, no player
		assertTrue(CrashRecovery.recover(new NullPointerException(), game));
		assertFalse(game.level, "no world stays loaded behind the page");
		assertTrue(game.calls.contains("leaveWorld"));
	}

	@Test void recoveryAsksTheAdapterToLeaveEvenBeforeALevelExists() {
		// The version-specific server lifetime is exercised against FabricPlatform in test_crash_recovery.py.
		assertTrue(CrashRecovery.recover(new NullPointerException(), game));
		assertTrue(game.calls.contains("leaveWorld"));
		assertTrue(opened instanceof CrashPage);
	}
}
