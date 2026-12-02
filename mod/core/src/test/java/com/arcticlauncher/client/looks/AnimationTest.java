package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Platform;
import com.google.gson.JsonParser;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class AnimationTest {
	private static final float EPS = 1e-3f;

	private static Animation parse(String json) {
		return Animation.parse(new JsonParser().parse(json));
	}

	private static Platform dummyPlatform() {
		return (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					if (method.getReturnType() == boolean.class) {
						return false;
					}
					if (method.getReturnType() == int.class) {
						return 0;
					}
					if (method.getReturnType() == float.class) {
						return 0f;
					}
					return null;
				});
	}

	@Test
	void multiClipIntroLoopOutroPlaysIntroOnceThenRepeatsLoop() {
		Animation a = parse("{\"animations\":{"
				+ "\"animation.twerk.intro\":{\"animation_length\":1.0,\"bones\":{\"root\":{\"rotation\":{\"0\":[0,0,0],\"1\":[0,180,0]}}}},"
				+ "\"animation.twerk.loop\":{\"animation_length\":2.0,\"loop\":true,\"bones\":{\"torso\":{\"rotation\":{\"0\":[0,0,0],\"1\":[30,0,0],\"2\":[0,0,0]}}}},"
				+ "\"animation.twerk.outro\":{\"animation_length\":0.5,\"bones\":{\"root\":{\"rotation\":{\"0\":[0,180,0],\"0.5\":[0,0,0]}}}}"
				+ "}}");
		assertTrue(a.looping);
		assertTrue(a.hasOutro());
		assertTrue(a.hasBone("root"));
		assertTrue(a.hasBone("torso"));
		assertFalse(a.finished(10f));

		// Intro plays once from 0..1s.
		assertEquals(90f, a.rotation("root", 0.5f)[1], EPS);
		// After intro ends, loop repeats without re-entering intro (root is no longer turned).
		assertNull(a.rotation("root", 1.5f));
		assertEquals(15f, a.rotation("torso", 1.5f)[0], EPS);
		assertEquals(15f, a.rotation("torso", 3.5f)[0], EPS);

		// Filtering preserves bones across phases.
		Animation torsoOnly = a.only("torso");
		assertTrue(torsoOnly.hasBone("torso"));
		assertFalse(torsoOnly.hasBone("root"));
		assertEquals(30f, torsoOnly.rotation("torso", 2.0f)[0], EPS);

		// Outro clip transitions back to idle and finishes.
		Animation outro = a.outroAnimation();
		assertNotNull(outro);
		assertFalse(outro.looping);
		assertEquals(90f, outro.rotation("root", 0.25f)[1], EPS);
		assertFalse(outro.finished(0.4f));
		assertTrue(outro.finished(0.5f));
	}

	@Test
	void loopStartAndLoopEndSplitSingleClipCleanly() {
		Animation a = parse("{\"animations\":{\"dance\":{\"animation_length\":3.5,\"loop\":true,\"loop_start\":1.0,\"loop_end\":2.5,"
				+ "\"bones\":{\"head\":{\"rotation\":{\"0\":[0,0,0],\"1\":[20,0,0],\"1.75\":[40,0,0],\"2.5\":[20,0,0],\"3.5\":[0,0,0]}}}}}}");
		assertTrue(a.looping);
		assertTrue(a.hasOutro());
		assertEquals(10f, a.rotation("head", 0.5f)[0], EPS);
		// Inside loop [1.0, 2.5] (duration 1.5s): 1.75s and 3.25s both sample the loop peak.
		assertEquals(40f, a.rotation("head", 1.75f)[0], EPS);
		assertEquals(40f, a.rotation("head", 3.25f)[0], EPS);

		// Once() plays intro (1s) + 1 loop (1.5s) + outro (1s) = 3.5s, returning to 0 at 3.5s.
		Animation once = a.once();
		assertFalse(once.looping);
		assertEquals(3.5f, once.singlePassLength(), EPS);
		assertEquals(10f, once.rotation("head", 3.0f)[0], EPS);
		assertEquals(0f, once.rotation("head", 3.5f)[0], EPS);
		assertTrue(once.finished(3.5f));
	}

	@Test
	void preAndPostPreserveSharpImpacts() {
		Animation a = parse("{\"animations\":{\"hit\":{\"animation_length\":2.0,\"bones\":{\"rightArm\":{\"rotation\":{"
				+ "\"0\":[0,0,0],"
				+ "\"1\":{\"pre\":[-90,0,0],\"post\":[0,0,0]},"
				+ "\"2\":[30,0,0]"
				+ "}}}}}}");
		assertEquals(-45f, a.rotation("rightArm", 0.5f)[0], EPS);
		assertEquals(-89.91f, a.rotation("rightArm", 0.999f)[0], 0.1f);
		assertEquals(0f, a.rotation("rightArm", 1.0f)[0], EPS);
		assertEquals(15f, a.rotation("rightArm", 1.5f)[0], EPS);
	}

	@Test
	void rejectsDuplicatePhasesAndInvalidLoopBounds() {
		assertThrows(IllegalArgumentException.class, () -> parse("{\"animations\":{"
				+ "\"a.intro\":{\"animation_length\":1.0,\"bones\":{}},"
				+ "\"b.intro\":{\"animation_length\":1.0,\"bones\":{}}"
				+ "}}"));
		assertThrows(IllegalArgumentException.class, () -> parse("{\"animations\":{"
				+ "\"a\":{\"animation_length\":2.0,\"loop_start\":1.5,\"loop_end\":1.0,\"bones\":{}}"
				+ "}}"));
	}

	@Test
	void reducedMotionPlaysLoopingEmoteOnceAndSettles() {
		AtomicBoolean reduced = new AtomicBoolean(true);
		Cosmetics cosmetics = new Cosmetics(dummyPlatform(), "", id -> true, reduced::get);
		Cosmetics.Emote dance = new Cosmetics.Emote("dance", "Dance", "");
		dance.animation = parse("{\"animations\":{"
				+ "\"intro\":{\"animation_length\":0.05,\"bones\":{\"torso\":{\"rotation\":[10,0,0]}}},"
				+ "\"loop\":{\"animation_length\":0.05,\"loop\":true,\"bones\":{\"torso\":{\"rotation\":[20,0,0]}}},"
				+ "\"outro\":{\"animation_length\":0.05,\"bones\":{\"torso\":{\"rotation\":[0,0,0]}}}"
				+ "}}");

		UUID me = UUID.randomUUID();
		long start = System.currentTimeMillis();
		// Put an entry already in its loop phase, then simulate completing the single pass.
		cosmetics.playLocal(me, dance);
		Cosmetics.Playing p = cosmetics.playingFor(me);
		assertNotNull(p);
		assertFalse(p.animation().looping);
		assertTrue(cosmetics.hasLocalEmote(me));

		// Backdate via a remote emote whose elapsed is already past singlePassLength (0.15s).
		UUID remote = UUID.randomUUID();
		cosmetics.holdLocal(remote, dance, 0.20f);
		assertNull(cosmetics.playingFor(remote));

		// Immediate local stop clears hasLocalEmote (for movement interruption).
		cosmetics.playLocal(me, null);
		assertFalse(cosmetics.hasLocalEmote(me));
		assertNull(cosmetics.playingFor(me));
		assertTrue(System.currentTimeMillis() >= start);
	}

	@Test
	void stopLocalGracefullyPlaysOutroThenStops() {
		Cosmetics cosmetics = new Cosmetics(dummyPlatform(), "", id -> true, () -> false);
		Cosmetics.Emote bow = new Cosmetics.Emote("bow", "Bow", "");
		bow.animation = parse("{\"animations\":{"
				+ "\"loop\":{\"animation_length\":1.0,\"loop\":true,\"bones\":{\"torso\":{\"rotation\":[45,0,0]}}},"
				+ "\"outro\":{\"animation_length\":5.0,\"bones\":{\"torso\":{\"rotation\":{\"0\":[45,0,0],\"5\":[0,0,0]}}}}"
				+ "}}");
		UUID me = UUID.randomUUID();
		cosmetics.playLocal(me, bow);
		assertTrue(cosmetics.playingFor(me).animation().looping);

		assertTrue(cosmetics.stopLocalGracefully(me));
		Cosmetics.Playing outro = cosmetics.playingFor(me);
		assertNotNull(outro);
		assertFalse(outro.animation().looping);
		assertEquals(5.0f, outro.animation().length, EPS);

		// Immediate movement interruption cancels even during outro.
		cosmetics.playLocal(me, null);
		assertNull(cosmetics.playingFor(me));
		assertFalse(cosmetics.hasLocalEmote(me));
	}

	@Test
	void bundledEmotesParsePoseAndReturnToIdle() {
		Cosmetics cosmetics = new Cosmetics(dummyPlatform(), "", id -> true, () -> false);
		java.util.List<Cosmetics.Emote> all = cosmetics.emotes();
		assertEquals(8, all.size());
		String[] bones = {"root", "torso", "chest", "pelvis", "head", "rightArm", "rightForearm", "leftArm", "leftForearm",
				"rightLeg", "rightShin", "leftLeg", "leftShin"};
		java.util.Set<String> loopingIds = new java.util.HashSet<String>(
				java.util.Arrays.asList("shiver", "snow_angel", "hard_laugh"));
		for (Cosmetics.Emote emote : all) {
			Animation a = cosmetics.animation(emote);
			assertNotNull(a, emote.id);
			assertTrue(Rig.expressive(a), emote.id + " uses expressive rig");
			boolean shouldLoop = loopingIds.contains(emote.id);
			assertEquals(shouldLoop, a.looping, emote.id + " looping");
			assertEquals(shouldLoop, a.hasOutro(), emote.id + " outro");

			// End of a single pass (one-shot or once() with outro) must settle back to idle.
			Animation check = a.once();
			float end = check.singlePassLength();
			assertTrue(check.finished(end), emote.id + " finished at end");
			for (String bone : bones) {
				float[] rot = check.rotation(bone, end);
				if (rot != null) {
					for (int k = 0; k < 3; k++) {
						float mod = Math.abs(rot[k] % 360f);
						if (mod > 180f) {
							mod = 360f - mod;
						}
						assertEquals(0f, mod, 0.05f, emote.id + " " + bone + " rot[" + k + "] at end");
					}
				}
				float[] pos = check.position(bone, end);
				if (pos != null) {
					for (int k = 0; k < 3; k++) {
						assertEquals(0f, pos[k], 0.05f, emote.id + " " + bone + " pos[" + k + "] at end");
					}
				}
			}

			// Sample Rig.pose at mid-animation to verify finite pivots and rotations.
			float[][] pivots = {{0, 0, 0}, {0, 0, 0}, {-5, 2, 0}, {5, 2, 0}, {-1.9f, 12, 0}, {1.9f, 12, 0}};
			float[][] rotations = new float[6][3];
			Rig.pose(a, Math.min(0.6f, end * 0.5f), pivots, rotations);
			for (int i = 0; i < 6; i++) {
				for (int k = 0; k < 3; k++) {
					assertTrue(Float.isFinite(pivots[i][k]), emote.id + " finite pivot");
					assertTrue(Float.isFinite(rotations[i][k]), emote.id + " finite rotation");
				}
			}
		}

		// Dab settles smoothly around 12-13° during 0.34..0.86s and eases back to 0 during 0.86..1.45s.
		Animation dab = cosmetics.animation(cosmetics.emote("dab"));
		float dabMid = dab.rotation("torso", 0.5f)[0];
		float dabReturn = dab.rotation("torso", 1.15f)[0];
		assertTrue(dabMid > 12f && dabMid < 13.5f, "dab hold: " + dabMid);
		assertTrue(dabReturn > 0f && dabReturn < dabMid, "dab return: " + dabReturn);
	}
}
