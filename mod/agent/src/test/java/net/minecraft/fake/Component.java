package net.minecraft.fake;

import java.util.List;

/** Like 1.19+ Component: an interface with a static literal(String). */
public interface Component {
	List<Component> getSiblings();

	String text();

	static Component literal(String text) {
		return new TextComponent(text);
	}
}
