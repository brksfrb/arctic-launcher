package net.minecraft.fake;

/** Like ResourceLocation: "namespace:path". */
public final class Location {
	private final String id;

	public Location(String id) {
		this.id = id;
	}

	@Override
	public String toString() {
		return id;
	}
}
