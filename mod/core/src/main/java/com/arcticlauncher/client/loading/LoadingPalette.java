package com.arcticlauncher.client.loading;

import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.style.Style;

/** The loading screen's colors, taken from the menu style but kept rich enough for a full-screen scene. */
final class LoadingPalette {
	final int skyTop, skyMid, horizon;
	/** Aurora from its bright lower edge up to its fading top. */
	final int auroraLow, auroraMid, auroraHigh;
	final int ridgeFar, ridgeMid, ridgeNear;
	final int snow, accent, ice, text, muted;

	LoadingPalette(Style s) {
		// Classic and Vanilla have no aurora color: theirs is moonlit silver with a hint of ice.
		boolean mono = s.aurora >>> 24 == 0;
		int night = 0xFF040A18;
		skyTop = Draw.mix(s.skyTop, night, mono ? .35f : .6f) | 0xFF000000;
		skyMid = Draw.mix(s.skyBottom, mono ? 0xFF101722 : 0xFF0B1B38, .55f) | 0xFF000000;
		horizon = Draw.mix(s.skyBottom, mono ? 0xFF3A4656 : 0xFF2C6288, .55f) | 0xFF000000;
		int glow = s.aurora | 0xFF000000;
		auroraLow = mono ? 0xFFC4DCE8 : Draw.mix(glow, 0xFF3CF7C0, .5f);
		auroraMid = mono ? 0xFF8FB2CC : Draw.mix(glow, 0xFF25A9F0, .7f);
		auroraHigh = mono ? 0xFF7C86B4 : 0xFF8A5CF6;
		ridgeFar = Draw.mix(s.mountainsBack, horizon, .45f) | 0xFF000000;
		ridgeMid = Draw.mix(s.mountainsBack, s.mountainsFront, .45f) | 0xFF000000;
		ridgeNear = Draw.mix(s.mountainsFront, night, .55f) | 0xFF000000;
		snow = mono ? 0xFFE6ECF2 : 0xFFD6ECFF;
		accent = s.accent | 0xFF000000;
		ice = Draw.mix(accent, 0xFFFFFFFF, .62f);
		text = 0xFFF4FAFF;
		muted = Draw.mix(s.muted | 0xFF000000, 0xFFD5E6F5, .5f);
	}
}
