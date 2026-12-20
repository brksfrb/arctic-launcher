package com.arcticlauncher.legacy;
//#if MC >= 1.8
public interface GlassQuad {
	LegacyGlassCtm.Variants arctic$ctm();
}
// 1.8+ only: 1.7.10 has no baked quads (its connected glass is chosen per face in GlassLegacyRenderMixin).
//#endif
