package com.arcticlauncher.mod.startup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PreInitGlfwTest {
	/** GLFW's error state: the queued codes, then 0. */
	private static final class Fake implements PreInitGlfw.Errors {
		final int[] codes;
		int taken;

		Fake(int... codes) {
			this.codes = codes;
		}

		@Override
		public int next() {
			return taken < codes.length ? codes[taken++] : 0;
		}

		@Override
		public String description() {
			return "The GLFW library is not initialized";
		}
	}

	@Test
	void nothingPendingChangesNothing() {
		List<String> warnings = new ArrayList<>();
		Fake errors = new Fake();
		assertEquals(0, PreInitGlfw.drain(errors, warnings::add));
		assertTrue(warnings.isEmpty());
		assertEquals(0, errors.taken);
	}

	@Test
	void aPendingErrorIsTakenAndLogged() {
		List<String> warnings = new ArrayList<>();
		Fake errors = new Fake(0x10001);
		assertEquals(1, PreInitGlfw.drain(errors, warnings::add));
		assertEquals(1, warnings.size());
		assertTrue(warnings.get(0).contains("[0x10001]The GLFW library is not initialized"), warnings.get(0));
		// What vanilla checks next finds nothing.
		assertEquals(0, errors.next());
	}

	@Test
	void everyQueuedErrorIsTaken() {
		List<String> warnings = new ArrayList<>();
		assertEquals(3, PreInitGlfw.drain(new Fake(0x10001, 0x10002, 0x10003), warnings::add));
		assertEquals(3, warnings.size());
	}

	@Test
	void anErrorSourceThatNeverEmptiesIsLeftAfterTheBound() {
		int[] asked = {0};
		PreInitGlfw.Errors stuck = new PreInitGlfw.Errors() {
			@Override
			public int next() {
				asked[0]++;
				return 0x10001;
			}

			@Override
			public String description() {
				return null;
			}
		};
		assertEquals(PreInitGlfw.MAX_DRAIN, PreInitGlfw.drain(stuck, line -> { }));
		assertEquals(PreInitGlfw.MAX_DRAIN, asked[0]);
	}

	@Test
	void aGlfwThatCannotBeAskedLeavesStartupAlone() {
		PreInitGlfw.Errors broken = new PreInitGlfw.Errors() {
			@Override
			public int next() {
				throw new UnsatisfiedLinkError("no glfw");
			}

			@Override
			public String description() {
				return null;
			}
		};
		assertEquals(0, PreInitGlfw.drain(broken, line -> { }));
	}
}
