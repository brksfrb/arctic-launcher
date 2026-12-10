package net.minecraft.fake;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/** Like the 1.13-1.19.2 vanilla pack: streams from the game jar, throws when missing. */
public class OldVanillaPack {
	private static final String ROOT = ".mcassetsroot";
	public static Map<String, String> files;

	public InputStream getResource(PackType type, Location at) throws IOException {
		InputStream in = getResourceAsStream(type, at);
		if (in != null) {
			return in;
		}
		throw new FileNotFoundException(at.toString());
	}

	protected InputStream getResourceAsStream(PackType type, Location at) {
		String text = files.get(at.toString());
		return text == null ? null : new ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	public boolean hasResource(PackType type, Location at) {
		return files.containsKey(at.toString());
	}

	public String root() {
		return ROOT;
	}
}
