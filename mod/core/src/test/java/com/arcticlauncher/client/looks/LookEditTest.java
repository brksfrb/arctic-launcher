package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** What a change to the look sends (the launcher's PUT /v1/look) and what it shows meanwhile. */
class LookEditTest {
	private static final String SKIN = "1111111111111111111111111111111111111111";
	private static final String CAPE = "2222222222222222222222222222222222222222";
	private static final String OTHER = "3333333333333333333333333333333333333333";

	private static Look published() {
		return new Look(SKIN, true, CAPE, Arrays.asList("halo", "wings"), true, 1);
	}

	@Test
	void wearingCosmeticsKeepsTheSkinAndCapeAsTheyAre() {
		JsonObject body = LookEdit.cosmetics(Arrays.asList("crown")).body(published());
		assertEquals("{\"skin\":{\"hash\":\"" + SKIN + "\",\"model\":\"slim\"},\"cape\":{\"hash\":\"" + CAPE + "\"},\"cosmetics\":[\"crown\"]}", body.toString());
	}

	@Test
	void aPartLeftOutIsTakenOff() {
		// No cape: the request has none (the server takes off what isn't sent); cosmetics that aren't sent stay.
		JsonObject noCape = LookEdit.noCape().body(published());
		assertFalse(noCape.has("cape"));
		assertTrue(noCape.has("skin"));
		assertFalse(noCape.has("cosmetics"));
		JsonObject noSkin = LookEdit.noSkin().body(published());
		assertFalse(noSkin.has("skin"));
		assertEquals(CAPE, noSkin.getAsJsonObject("cape").get("hash").getAsString());
		// Nothing published yet: only what the change sets.
		assertEquals("{\"cosmetics\":[]}", LookEdit.cosmetics(Collections.<String>emptyList()).body(null).toString());
	}

	@Test
	void capesGoByPresetIdOrByHash() {
		assertEquals("{\"preset\":\"aurora\"}", LookEdit.capePreset("aurora", OTHER).body(published()).get("cape").toString());
		assertEquals("{\"hash\":\"" + OTHER + "\"}", LookEdit.capeHash(OTHER).body(published()).get("cape").toString());
		// Shown at once with the preset's image, before the server names it.
		assertEquals(OTHER, LookEdit.capePreset("aurora", OTHER).applyTo(published(), 5).cape);
	}

	@Test
	void aSkinIsAHashTheServerHasOrANewImageWithItsArmModel() {
		assertEquals("{\"hash\":\"" + OTHER + "\",\"model\":\"classic\"}", LookEdit.skin(OTHER, false).body(published()).get("skin").toString());
		byte[] png = {1, 2, 3, 4};
		LookEdit upload = LookEdit.skinPng(png, true);
		JsonObject skin = upload.body(published()).getAsJsonObject("skin");
		assertEquals(Base64.getEncoder().encodeToString(png), skin.get("png").getAsString());
		assertEquals("slim", skin.get("model").getAsString());
		assertFalse(skin.has("hash"));
		// It shows at once under the name the server will keep it by (its SHA-1).
		assertEquals(AssetCache.sha1(png), upload.applyTo(published(), 5).skin);
		assertTrue(upload.applyTo(null, 5).slim);
	}

	@Test
	void switchingArmsKeepsEverythingElse() {
		Look after = LookEdit.skin(SKIN, false).applyTo(published(), 9);
		assertFalse(after.slim);
		assertEquals(SKIN, after.skin);
		assertEquals(CAPE, after.cape);
		assertEquals(Arrays.asList("halo", "wings"), after.cosmetics);
	}

	@Test
	void changesMadeWhileSavingMergeAndTheLaterOneCounts() {
		LookEdit merged = LookEdit.cosmetics(Arrays.asList("halo")).then(LookEdit.capePreset("aurora", OTHER))
				.then(LookEdit.cosmetics(Arrays.asList("crown"))).then(LookEdit.noCape());
		JsonObject body = merged.body(published());
		assertFalse(body.has("cape"), "the cape was taken off last");
		assertEquals("[\"crown\"]", body.get("cosmetics").toString());
		assertEquals(SKIN, body.getAsJsonObject("skin").get("hash").getAsString());
		Look shown = merged.applyTo(published(), 3);
		assertNull(shown.cape);
		assertEquals(Arrays.asList("crown"), shown.cosmetics);
		// A cape picked together with the cosmetics it leaves on (a flat cape taking off a 3D one) is one request.
		JsonObject both = LookEdit.capePreset("aurora", OTHER).then(LookEdit.cosmetics(Arrays.asList("halo"))).body(published());
		assertEquals("{\"preset\":\"aurora\"}", both.get("cape").toString());
		assertEquals("[\"halo\"]", both.get("cosmetics").toString());
	}

	@Test
	void theFirstLookOfAnAccountStartsFromNothing() {
		Look first = LookEdit.cosmetics(Arrays.asList("halo")).applyTo(null, 7);
		assertNull(first.skin);
		assertNull(first.cape);
		assertEquals(Arrays.asList("halo"), first.cosmetics);
	}
}
