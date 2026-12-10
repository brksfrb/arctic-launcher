package net.minecraft.fake;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Like the 1.19.3+ vanilla pack: suppliers, and listings into an output. */
public class NewVanillaPack {
	public interface ResourceOutput extends BiConsumer<Location, IoSupplier<InputStream>> {
	}

	private final Map<String, String> files;

	NewVanillaPack(List<String> roots, Map<String, String> files) {
		this.files = files;
	}

	public IoSupplier<InputStream> getResource(PackType type, Location at) {
		final String text = files.get(at.toString());
		return text == null ? null : () -> new ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	public void listResources(PackType type, String namespace, String path, ResourceOutput output) {
		for (final Map.Entry<String, String> e : files.entrySet()) {
			if (e.getKey().startsWith(namespace + ":" + path + "/")) {
				output.accept(new Location(e.getKey()),
						() -> new ByteArrayInputStream(e.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
			}
		}
	}
}
