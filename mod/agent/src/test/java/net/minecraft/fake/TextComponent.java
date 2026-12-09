package net.minecraft.fake;

import java.util.Collections;
import java.util.List;

/** Like 1.13-1.18 StringTextComponent / TextComponent. */
public class TextComponent implements Component {
	private final String text;

	public TextComponent(String text) {
		this.text = text;
	}

	@Override
	public List<Component> getSiblings() {
		return Collections.emptyList();
	}

	@Override
	public String text() {
		return text;
	}
}
