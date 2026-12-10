package com.arcticlauncher.client.menu;

import com.arcticlauncher.client.hud.Hud;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HudCardSnapTest {
    @Test void cardSnapsToScreenCenterAndEdgesLikeWidgets() {
        Snapper s = new Snapper();
        List<int[]> none = new ArrayList<int[]>();
        int[] at = HudEditor.snapCard(s, (800 - 300) / 2 + 3, Hud.MARGIN + 2, 800, 600, none);
        assertEquals((800 - 300) / 2, at[0]);
        assertEquals(Hud.MARGIN, at[1]);
        // Far from any candidate: left alone.
        int[] free = HudEditor.snapCard(new Snapper(), 40, 123, 800, 600, none);
        assertArrayEquals(new int[] {40, 123}, free);
    }

    @Test void cardSnapsToOtherWidgets() {
        List<int[]> others = new ArrayList<int[]>();
        others.add(new int[] {100, 200, 80, 16});
        int[] at = HudEditor.snapCard(new Snapper(), 103, 200 + 16 + Hud.GAP + 2, 800, 600, others);
        assertEquals(100, at[0]);
        assertEquals(200 + 16 + Hud.GAP, at[1]);
    }
}
