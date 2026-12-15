package com.arcticlauncher.client.hud;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IconTintTest {
    @Test void colorWithoutAlphaBecomesOpaque() {
        assertEquals(0xFF33CC66, TextWidget.iconTint(0x0033CC66));
    }
    @Test void alphaIsKept() {
        assertEquals(0x8033CC66, TextWidget.iconTint(0x8033CC66));
        assertEquals(0xFF112233, TextWidget.iconTint(0xFF112233));
    }
}
