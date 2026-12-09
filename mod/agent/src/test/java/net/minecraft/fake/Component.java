package net.minecraft.fake;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Like 1.19+ Component: an interface with a static literal(String); 1.16+ text is visited part by part. */
public interface Component {
	List<Component> getSiblings();

	String text();

	default <T> Optional<T> visit(Function<String, Optional<T>> visitor) {
		return visitor.apply(text());
	}

	static Component literal(String text) {
		return new TextComponent(text);
	}
}
