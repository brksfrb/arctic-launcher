package net.minecraft.fake;

import java.util.Collections;
import java.util.List;

/** Like 1.13-1.15 StringTextComponent: drawn as one §-coded string, nothing returns an Optional. */
public class FlatTextComponent {
	private final String text;

	public FlatTextComponent(String text) {
		this.text = text;
	}

	public List<FlatTextComponent> getSiblings() {
		return Collections.emptyList();
	}

	public String getFormattedText() {
		return text;
	}
}
