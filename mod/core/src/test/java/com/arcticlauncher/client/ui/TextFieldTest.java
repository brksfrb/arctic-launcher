package com.arcticlauncher.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Keys;
import org.junit.jupiter.api.Test;

class TextFieldTest {
	@Test
	void ctrlBackspaceRemovesTheLastWordAndTheSpacesAfterIt() {
		assertEquals(6, TextField.wordStart("hello world"));
		assertEquals(6, TextField.wordStart("hello world  "));
		assertEquals(0, TextField.wordStart("hello"));
		assertEquals(0, TextField.wordStart(""));
	}

	@Test
	void clearButtonSitsInsideTheRightEndOfTheBox() {
		assertEquals(86, ClearButton.left(0, 100));
		assertTrue(ClearButton.hit(95, 8, 0, 0, 100, 16));
		assertTrue(ClearButton.hit(86, 0, 0, 0, 100, 16));
		assertFalse(ClearButton.hit(85.9, 8, 0, 0, 100, 16));
		assertFalse(ClearButton.hit(100, 8, 0, 0, 100, 16));
		assertFalse(ClearButton.hit(95, 16, 0, 0, 100, 16));
	}

	@Test
	void clickOnTheClearButtonEmptiesTheBoxAndFiresChange() {
		int[] changes = {0};
		TextField field = new TextField("hint", 32, TextField.ANY).clearable().onChange(() -> changes[0]++).text("abc");
		field.bounds(0, 0, 100, 16);
		assertTrue(field.click(95, 8, Keys.MOUSE_LEFT));
		assertEquals("", field.text());
		assertEquals(1, changes[0]);
	}
}
