package com.arcticlauncher.client.ctm;

import java.awt.image.BufferedImage;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import javax.imageio.ImageIO;

/** Loads full-method OptiFine/MCPatcher glass tiles once per resource reload. */
public final class GlassPacks {
	public interface Resources {
		Collection<String> properties() throws IOException;
		InputStream open(String name) throws IOException;
		default String description() { return getClass().getName(); }
	}

	/** The owner closes the data stream and any companion metadata stream together. */
	public static InputStream ownedStream(InputStream data, Closeable owner) {
		return new FilterInputStream(data) {
			@Override public void close() throws IOException { owner.close(); }
		};
	}

	@FunctionalInterface
	public interface Loader { GlassPacks load() throws IOException; }
	private static final Logger LOGGER = Logger.getLogger(GlassPacks.class.getName());

	/** Last boundary around adapter work called by the atlas hooks, on every version. */
	public static GlassPacks safeLoad(String source, Loader loader) {
		try { return loader.load(); }
		catch (IOException | RuntimeException failure) {
			warn(source, failure);
			return EMPTY;
		}
	}

	/** Log at the boundary that handles the failure; callers must not rethrow it. */
	public static void warn(String source, Exception failure) {
		LOGGER.log(Level.WARNING, "[Arctic CTM] Skipping " + source + "; using default glass where needed", failure);
	}

	static final String[] COLORS = {"white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"};
	private final Map<String, BufferedImage[]> tiles;
	public static final GlassPacks EMPTY = new GlassPacks(Collections.emptyMap());
	private GlassPacks(Map<String, BufferedImage[]> tiles) { this.tiles = tiles; }

	public static GlassPacks load(Resources resources) {
		Map<String, BufferedImage[]> tiles = new LinkedHashMap<>();
		try {
			List<String> paths = new ArrayList<>(resources.properties());
			for (String path : paths) {
				List<String> matches;
				BufferedImage[] images;
				try (InputStream stream = resources.open(path)) {
					Properties p = new Properties(); p.load(stream);
					String method = p.getProperty("method", "ctm");
					boolean compact = method.equals("ctm_compact");
					if (!method.equals("ctm") && !compact) continue;
					// These predicates need world-dependent selection and must not become global rules.
					if (p.containsKey("biomes") || p.containsKey("heights") || p.containsKey("minHeight") || p.containsKey("maxHeight") || p.containsKey("name")) continue;
					if (!p.getProperty("faces", "all").equals("all")) continue;
					matches = matches(p, path);
					if (matches.isEmpty()) continue;
					List<String> names = expand(p.getProperty("tiles", compact ? "0-4" : "0-46"));
					if (names.size() < (compact ? 5 : GlassTiles.COUNT)) continue;
					images = new BufferedImage[compact ? names.size() : GlassTiles.COUNT];
					for (int i = 0; i < images.length; i++) {
						String tile = resolve(path, names.get(i));
						try (InputStream png = resources.open(tile)) {
							images[i] = ImageIO.read(png);
							if (images[i] == null) throw new IOException("Unsupported CTM image");
						} catch (IOException | RuntimeException failure) {
							throw new IOException("CTM tile " + tile, failure);
						}
					}
					if (compact) images = compact(images, p);
				} catch (IOException | RuntimeException failure) {
					// Report once for the rule, including the tile path when decoding failed.
					warn(path + " in " + resources.description(), failure);
					continue;
				}
				for (String match : matches) if (!tiles.containsKey(match)) tiles.put(match, images);
			}
		} catch (IOException | RuntimeException failure) {
			warn("resource enumeration in " + resources.description(), failure);
			return EMPTY;
		}
		return new GlassPacks(tiles);
	}

	/** Expand the compact format's four corner quadrants into the full atlas set. */
	static BufferedImage[] compact(BufferedImage[] tiles, Properties properties) {
		BufferedImage[] full = new BufferedImage[GlassTiles.COUNT];
		int w = tiles[0].getWidth(), h = tiles[0].getHeight();
		for (int i = 0; i < full.length; i++) {
			String replacement = properties.getProperty("ctm." + i);
			if (replacement != null) {
				int index = Integer.parseInt(replacement);
				if (index >= 0 && index < tiles.length) { full[i] = tiles[index]; continue; }
			}
			int mask = GlassTiles.mask(i);
			BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
			for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
				boolean left = x < w / 2, top = y < h / 2;
				boolean horizontal = (mask & (left ? 1 : 16)) != 0;
				boolean vertical = (mask & (top ? 64 : 4)) != 0;
				boolean diagonal = (mask & (left ? (top ? 128 : 2) : (top ? 32 : 8))) != 0;
				int index = horizontal && vertical ? (diagonal ? 1 : 4) : horizontal ? 3 : vertical ? 2 : 0;
				BufferedImage tile = tiles[index];
				image.setRGB(x, y, tile.getRGB(x * tile.getWidth() / w, y * tile.getHeight() / h));
			}
			full[i] = image;
		}
		return full;
	}

	/** Legacy pack enumeration; files are ordered from highest to lowest priority. */
	public static GlassPacks files(final List<java.io.File> files) {
		return load(fileResources(files));
	}

	/** Enumerate file-backed active packs; callers may resolve streams through the resource manager. */
	public static Resources fileResources(final List<java.io.File> files) {
		return new Resources() {
			// One warning per bad pack per reload; later opens skip packs that could not be scanned.
			private final Set<java.io.File> failed = new HashSet<>();
			private void failed(java.io.File file, Exception failure) {
				if (failed.add(file)) warn("pack " + file, failure);
			}
			@Override public String description() { return "file packs " + files; }
			@Override public Collection<String> properties() throws IOException {
				java.util.Set<String> result = new java.util.LinkedHashSet<>();
				for (java.io.File file : files) {
					if (file == null || failed.contains(file)) continue;
					try {
						if (!file.exists()) continue;
						List<String> paths = new ArrayList<>();
						if (file.isDirectory()) {
							try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(file.toPath())) {
								walk.filter(java.nio.file.Files::isRegularFile).forEach(path -> paths.add(file.toPath().relativize(path).toString().replace('\\', '/')));
							}
						} else if (file.isFile()) {
							try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file)) {
								java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
								while (entries.hasMoreElements()) paths.add(entries.nextElement().getName());
							}
						}
						Collections.sort(paths);
						for (String path : paths) if (path.startsWith("assets/") && path.endsWith(".properties") && (path.contains("/optifine/ctm/") || path.contains("/mcpatcher/ctm/"))) {
							int slash = path.indexOf('/', 7);
							if (slash > 7) result.add(path.substring(7, slash) + ":" + path.substring(slash + 1));
						}
					} catch (IOException | RuntimeException failure) { failed(file, failure); }
				}
				return result;
			}
			@Override public InputStream open(String name) throws IOException {
				String path = "assets/" + name.replace(':', '/');
				if (path.contains("..")) throw new IOException("invalid resource path");
				for (java.io.File file : files) {
					if (file == null || failed.contains(file)) continue;
					try {
						if (!file.exists()) continue;
						if (file.isDirectory()) {
							java.io.File resource = new java.io.File(file, path);
							if (resource.isFile()) return new java.io.FileInputStream(resource);
						} else if (file.isFile()) {
							final java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file);
							try {
								java.util.zip.ZipEntry entry = zip.getEntry(path);
								if (entry == null) { zip.close(); continue; }
								return new java.io.FilterInputStream(zip.getInputStream(entry)) {
									@Override public void close() throws IOException { try { super.close(); } finally { zip.close(); } }
								};
							} catch (IOException | RuntimeException failure) { zip.close(); throw failure; }
						}
					} catch (IOException | RuntimeException failure) {
						// A bad entry must not hide the other rules in this same pack.
						throw new IOException("CTM resource " + name + " in pack " + file, failure);
					}
				}
				throw new java.io.FileNotFoundException(name);
			}
		};
	}

	/** Return ARGB pixels for a preferred tile, or null when synthesis should be used. */
	public BufferedImage tile(String sprite, int tile) {
		BufferedImage[] images = select(canonical(sprite), tile / GlassTiles.COUNT);
		return images == null ? null : images[tile % GlassTiles.COUNT];
	}

	private BufferedImage[] select(String texture, int bank) {
		String block = GlassTiles.bankName(bank);
		for (Map.Entry<String, BufferedImage[]> rule : tiles.entrySet()) {
			String selectors = rule.getKey();
			int separator = selectors.indexOf('|');
			boolean blockMatches = selectors.startsWith("*|")
					|| separator == block.length() && selectors.startsWith(block);
			boolean textureMatches = selectors.length() == separator + 2 && selectors.charAt(separator + 1) == '*'
					|| selectors.length() == separator + 1 + texture.length() && selectors.endsWith(texture);
			if (blockMatches && textureMatches) return rule.getValue();
		}
		return null;
	}

	/** Map each block bank to the first bank using the same rule or synthesized tiles. */
	public int[] variantBanks(String sprite) {
		int[] banks = new int[GlassTiles.BANKS];
		if (tiles.isEmpty()) return banks;
		String texture = canonical(sprite);
		Map<BufferedImage[], Integer> first = new IdentityHashMap<>();
		for (int bank = 0; bank < banks.length; bank++) {
			BufferedImage[] selected = select(texture, bank);
			Integer earlier = first.putIfAbsent(selected, bank);
			banks[bank] = earlier == null ? bank : earlier;
		}
		return banks;
	}

	/** List only the tiles that need an atlas entry, with one tile per bank when joining is off. */
	public IntStream atlasTiles(String sprite, int tileCount) {
		if (!acceptsSprite(sprite)) return IntStream.empty();
		int[] banks = variantBanks(sprite);
		return IntStream.range(0, banks.length).filter(bank -> banks[bank] == bank)
				.flatMap(bank -> IntStream.range(bank * GlassTiles.COUNT, bank * GlassTiles.COUNT + tileCount));
	}

	public boolean acceptsSprite(String sprite) {
		String texture = canonical(sprite);
		if (texture.indexOf('/') < 0 && GlassTiles.glass(sprite)) return true;
		String suffix = "|" + texture;
		for (String key : tiles.keySet()) if (key.endsWith(suffix)) return true;
		return false;
	}

	public static String canonical(String sprite) {
		int colon = sprite.indexOf(':');
		String namespace = colon < 0 ? "minecraft" : sprite.substring(0, colon);
		String name = sprite.substring(colon + 1);
		if (name.endsWith(".png")) name = name.substring(0, name.length() - 4);
		if (name.startsWith("textures/block/") || name.startsWith("textures/blocks/")) name = name.substring(9);
		if (name.startsWith("block/")) name = name.substring(6);
		else if (name.startsWith("blocks/")) name = name.substring(7);
		// Preserve namespaces and custom paths even when their basename is a glass texture.
		if (!namespace.equals("minecraft") || name.contains("/")) return namespace + ":" + name;
		if (name.equals("glass_pane")) name = "glass";
		if (name.endsWith("_stained_glass_pane")) name = name.substring(0, name.length() - 5);
		if (name.startsWith("glass_") && GlassTiles.glass("minecraft:" + name)) name = name.substring(6) + "_stained_glass";
		if (name.equals("silver_stained_glass")) name = "light_gray_stained_glass";
		return namespace + ":" + name;
	}

	private static List<String> matches(Properties p, String path) {
		List<String> blockMatches = new ArrayList<>();
		String blocks = p.getProperty("matchBlocks", "");
		String meta = p.getProperty("metadata", "0-15");
		for (String name : blocks.trim().split("\\s+")) {
			if (name.isEmpty()) continue;
			String bare = name.startsWith("minecraft:") ? name.substring(10) : name;
			if (bare.equals("20") || bare.equals("102")) {
				blockMatches.add(GlassTiles.bankName(bare.equals("20") ? 0 : 1));
			} else if (bare.matches("(?:95|160|stained_glass|stained_glass_pane)(?::[0-9-]+)?")) {
				int colon = bare.indexOf(':');
				String base = colon < 0 ? bare : bare.substring(0, colon);
				String data = colon < 0 ? meta : bare.substring(colon + 1);
				String id = base.equals("160") || base.equals("stained_glass_pane")
						? "minecraft:stained_glass_pane" : "minecraft:stained_glass";
				for (String n : expand(data)) {
					int bank = GlassTiles.bank(id, Integer.parseInt(n));
					if (bank >= 0) blockMatches.add(GlassTiles.bankName(bank));
				}
			} else {
				int bank = GlassTiles.bank(name.indexOf(':') < 0 ? "minecraft:" + name : name, 0);
				if (bank >= 0) blockMatches.add(GlassTiles.bankName(bank));
			}
		}
		List<String> textureMatches = new ArrayList<>();
		for (String name : p.getProperty("matchTiles", "").trim().split("\\s+")) {
			if (!name.isEmpty()) textureMatches.add(canonical(name));
		}
		if (!p.containsKey("matchBlocks") && !p.containsKey("matchTiles")) {
			String name = canonical(path.substring(0, path.indexOf(':') + 1)
					+ path.substring(path.lastIndexOf('/') + 1, path.length() - ".properties".length()));
			if (GlassTiles.glass(name)) textureMatches.add(name);
		}
		if (!p.containsKey("matchBlocks")) blockMatches.add("*");
		if (!p.containsKey("matchTiles") && p.containsKey("matchBlocks")) textureMatches.add("*");
		List<String> result = new ArrayList<>();
		for (String block : blockMatches) for (String texture : textureMatches) result.add(block + "|" + texture);
		return result;
	}

	static List<String> expand(String value) {
		List<String> out = new ArrayList<>();
		for (String token : value.trim().split("[ ,]+")) {
			if (token.matches("[0-9]+-[0-9]+")) {
				String[] ends = token.split("-");
				int start = Integer.parseInt(ends[0]), end = Integer.parseInt(ends[1]);
				if (start > 4096 || end > 4096 || end < start || (long) end - start > 4096) throw new IllegalArgumentException("tile range");
				for (long i = start; i <= end; i++) out.add(Long.toString(i));
			} else if (!token.isEmpty()) out.add(token);
		}
		return out;
	}

	static String resolve(String properties, String tile) {
		String namespace = properties.substring(0, properties.indexOf(':'));
		String directory = properties.substring(properties.indexOf(':') + 1, properties.lastIndexOf('/') + 1);
		String path;
		if (tile.startsWith("~/")) path = "optifine/" + tile.substring(2);
		else if (tile.startsWith("/")) path = tile.substring(1);
		else if (tile.startsWith("textures/") || tile.startsWith("optifine/") || tile.startsWith("mcpatcher/")) path = tile;
		else path = directory + (tile.startsWith("./") ? tile.substring(2) : tile);
		if (tile.contains(":")) { namespace = tile.substring(0, tile.indexOf(':')); path = tile.substring(tile.indexOf(':') + 1); }
		if (!namespace.matches("[a-z0-9_.-]+") || !path.matches("[a-z0-9/._-]+")) throw new IllegalArgumentException("Invalid CTM tile identifier: " + namespace + ":" + path);
		return namespace + ":" + path + (path.endsWith(".png") ? "" : ".png");
	}
}
