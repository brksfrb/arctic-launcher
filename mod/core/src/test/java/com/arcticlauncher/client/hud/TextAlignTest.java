package com.arcticlauncher.client.hud;

import com.arcticlauncher.client.config.HudSlot;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TextAlignTest {
    @Test void defaultsToLeft() {
        assertEquals(HudSlot.START, new HudSlot(true).align);
    }

    @Test void placesTextLeftCenterRightWithBackground() {
        int left = TextWidget.textX(HudSlot.START, 100, 40, true);
        int center = TextWidget.textX(HudSlot.CENTER, 100, 40, true);
        int right = TextWidget.textX(HudSlot.END, 100, 40, true);
        assertEquals(30, center);
        assertEquals(5, left);
        assertEquals(55, right);
    }

    @Test void flushLeftWithoutBackground() {
        assertEquals(0, TextWidget.textX(HudSlot.END, 100, 40, false));
        assertEquals(0, TextWidget.textX(HudSlot.CENTER, 100, 40, false));
    }
}
