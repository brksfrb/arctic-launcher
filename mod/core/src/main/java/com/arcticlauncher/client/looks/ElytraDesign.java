package com.arcticlauncher.client.looks;

import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import javax.imageio.ImageIO;

/** A cape's wing silhouette, metalwork and animation rate. One model is shared by all its frames. */
final class ElytraDesign {
	private static final Map<String, ElytraDesign> BY_ID = new HashMap<>();
	private static final Map<String, ElytraDesign> BY_COSMETIC = new HashMap<>();
	private static final Map<String, ElytraDesign> BY_HASH = new HashMap<>();
	private static final Map<String, ElytraDesign> BY_FACE = new HashMap<>();
	private static final ElytraDesign CUSTOM = new ElytraDesign(8, 8, 19, 3, 1, 2, 0x879aab);
	private static final int PANEL = 26;
	private static final int HEIGHT = 60;
	private static final int ATLAS_WIDTH = 128;
	private static final int ATLAS_HEIGHT = 64;

	static {
		try (BufferedReader in = new BufferedReader(new InputStreamReader(
				ElytraDesign.class.getResourceAsStream("/arctic/elytra-designs.txt"), StandardCharsets.UTF_8))) {
			String line;
			while ((line = in.readLine()) != null) {
				if (line.isEmpty() || line.startsWith("#")) {
					continue;
				}
				String[] row = line.split(" ");
				ElytraDesign design = new ElytraDesign(Integer.parseInt(row[1]),
						Float.parseFloat(row[2]), Float.parseFloat(row[3]), Float.parseFloat(row[4]),
						Float.parseFloat(row[5]), Float.parseFloat(row[6]), Integer.parseInt(row[7], 16));
				if (row[8].equals("-")) {
					BY_COSMETIC.put(row[0], design);
					continue;
				}
				BY_ID.put(row[0], design);
				BY_HASH.put(row[8], design);
				if (row[9].startsWith("@")) {
					BY_FACE.put(row[9].substring(1), design);
				} else if (!row[9].equals("-")) {
					BY_HASH.put(row[9], design);
				}
			}
		} catch (IOException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	final int fps;
	final ElytraModel model;
	private final int trim;

	private ElytraDesign(int fps, float span, float length, float sweep, float scallop, float camber, int trim) {
		this.fps = fps;
		this.model = new ElytraModel(span, length, sweep, scallop, camber);
		this.trim = trim;
	}

	static ElytraDesign forHash(String hash) {
		return BY_HASH.get(hash);
	}

	static ElytraDesign forArt(String hash, Preset preset, BufferedImage image) {
		ElytraDesign design = preset == null ? null : BY_ID.get(preset.id);
		if (design == null) {
			design = forHash(hash);
		}
		if (design == null && image.getWidth() / 2 == image.getHeight()) {
			design = BY_FACE.get(faceKey(image));
		}
		return design == null ? CUSTOM : design;
	}

	/** The six modeled capes share the same face layout on their base cube. */
	static ElytraDesign forCosmetic(String id) {
		return BY_COSMETIC.get(id);
	}

	static BufferedImage cosmeticFaces(BufferedImage image) throws IOException {
		if (image.getWidth() < 63 || image.getHeight() < 33) {
			throw new IOException("invalid modeled cape texture");
		}
		BufferedImage faces = new BufferedImage(128, 64, BufferedImage.TYPE_INT_ARGB);
		faces.setRGB(2, 2, 20, 32, image.getRGB(43, 1, 20, 32, null, 0, 20), 0, 20);
		faces.setRGB(24, 2, 20, 32, image.getRGB(1, 1, 20, 32, null, 0, 20), 0, 20);
		return faces;
	}

	/** The server can encode the first frame as a fresh PNG when a cape has no painted still. */
	private static String faceKey(BufferedImage image) {
		int scale = image.getWidth() / 64;
		long key = 0xcbf29ce484222325L;
		for (int y = 1; y <= 16; y++) {
			for (int x = 1; x <= 10; x++) {
				key ^= Integer.toUnsignedLong(image.getRGB(x * scale, y * scale));
				key *= 0x100000001b3L;
			}
		}
		return Long.toHexString(key);
	}

	static BufferedImage decode(byte[] png) throws IOException {
		BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
		if (image == null) {
			throw new IOException("invalid cape PNG");
		}
		return image;
	}

	/** Paint a separate wing atlas for each frame. Thin faces use their own continuous metal trim. */
	byte[] atlas(BufferedImage cape) throws IOException {
		int frames = Looks.capeFrames(cape.getWidth(), cape.getHeight());
		if (frames < 1 || cape.getWidth() % 64 != 0) {
			throw new IOException("invalid cape frames");
		}
		int scale = Math.min(4, cape.getWidth() / 64);
		int width = ATLAS_WIDTH * scale;
		int height = ATLAS_HEIGHT * scale;
		BufferedImage atlas = new BufferedImage(width, height * frames, BufferedImage.TYPE_INT_ARGB);
		for (int f = 0; f < frames; f++) {
			int top = f * height;
			int capeTop = f * cape.getWidth() / 2;
			for (int y = 0; y < height; y++) {
				int py = Math.max(0, Math.min(HEIGHT * scale - 1, y - 2 * scale));
				for (int x = 0; x < width; x++) {
					int panel = x / (32 * scale);
					int px = Math.max(0, Math.min(PANEL * scale - 1, x % (32 * scale) - 2 * scale));
					int face = pixel(cape, capeTop, panel, px, py, scale);
					atlas.setRGB(x, top + y, x < 124 * scale ? face : edge(x / (float) scale));
				}
			}
		}
		ByteArrayOutputStream png = new ByteArrayOutputStream();
		ImageIO.write(atlas, "png", png);
		return png.toByteArray();
	}

	private int pixel(BufferedImage cape, int top, int panel, int x, int y, int scale) {
		// Split the motif between the two wings. Reverse the left panel so both root edges meet.
		float across = (x + .5f) / (PANEL * scale);
		float down = (y + .5f) / (HEIGHT * scale);
		int source = cape.getWidth() / 64;
		int faceStart = panel < 2 ? 1 : 12;
		int sx = faceStart * source + (int) ((panel % 2 == 0 ? 1 - across : 1 + across) * 5 * source);
		int sy = top + source + (int) (down * 16 * source);
		int art = cape.getRGB(sx, sy);
		// Opaque wing material behind transparent art, with a shaded rib running through the camber.
		int ground = shade(trim, panel < 2 ? .27f : .19f);
		int color = mix(ground, art, (art >>> 24) / 255f);
		float rib = Math.max(0, 1 - Math.abs(across - (.48f - .15f * down)) * 25);
		return 0xff000000 | mix(shade(color, panel < 2 ? 1f : .73f), trim, .22f * rib);
	}

	private int edge(float x) {
		float bevel = Math.max(0, 1 - Math.abs(x - 126) * .5f);
		return 0xff000000 | shade(trim, .34f + .46f * bevel);
	}

	private static int shade(int rgb, float light) {
		return mix(0, rgb, light);
	}

	private static int mix(int a, int b, float t) {
		int result = 0;
		for (int shift = 0; shift <= 16; shift += 8) {
			int start = a >> shift & 255;
			int end = b >> shift & 255;
			result |= Math.round(start + (end - start) * t) << shift;
		}
		return result;
	}
}
