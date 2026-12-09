package com.arcticlauncher.agent;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * The Arctic badge pictures, as the Arctic Client makes them (its {@code Badge} and {@code BrandMark}):
 * the same 256-pixel masters (the client's {@code assets/arctic/badge*.png}), the same styles, role
 * colours and Lanczos-3 downscale. Pure Java (no AWT): reads and writes the plain RGBA PNGs it needs.
 */
final class BadgeArt {
	/** Style ids as the looks API sends them ({@code badge_style}), and their master pictures. */
	static final String[] STYLES = {"badge", "badge_ice_tile", "badge_line_tile"};
	/** {@code badge_role} values the client knows; anything else is the plain badge. */
	static final String[] ROLES = {"", "founder", "dev", "admin", "mod", "beta"};
	static final int[] COLORS = {0x2EB1EC, 0xD99A0B, 0xA8B4C0, 0xFF5A5A, 0x2563EB, 0xB07CFF};
	/** Name tags: 8 units, the name 2 units after it (client {@code Badge.SIZE}, {@code advance}). */
	static final int TAG_SIZE = 8;
	/** Player list: 9 units, the name 2 units after it. */
	static final int TAB_SIZE = 9;
	static final int GAP = 2;
	static final int MASTER = 256;
	private static final int REF_RGB = 0x2EB1EC;
	private static final int LANCZOS_A = 3;
	private static final Charset ASCII = Charset.forName("US-ASCII");

	private static final ConcurrentHashMap<Integer, int[]> MASTERS = new ConcurrentHashMap<Integer, int[]>();

	private BadgeArt() {}

	static int size(boolean tab) {
		return tab ? TAB_SIZE : TAG_SIZE;
	}

	/** How far the name moves right for the badge. */
	static int advance(boolean tab) {
		return size(tab) + GAP;
	}

	/** A {@code badge_style} value: unknown and malformed styles are the default (0), as in the client. */
	static int style(Object value) {
		if (!(value instanceof Number)) {
			return 0;
		}
		double d = ((Number) value).doubleValue();
		return d == Math.rint(d) && d >= 0 && d < STYLES.length ? (int) d : 0;
	}

	/** A {@code badge_role} value: the index of an allowlisted role, else 0 (never server text as a name). */
	static int role(Object value) {
		for (int i = 1; i < ROLES.length; i++) {
			if (ROLES[i].equals(value)) {
				return i;
			}
		}
		return 0;
	}

	/** Index of a (style, role) pair: 0 .. {@link #variants()} - 1. */
	static int variant(int style, int role) {
		int s = style >= 0 && style < STYLES.length ? style : 0;
		int r = role >= 0 && role < ROLES.length ? role : 0;
		return s * ROLES.length + r;
	}

	static int variants() {
		return STYLES.length * ROLES.length;
	}

	/** The 256-pixel master of a variant, recoloured for the role as the client does. */
	static int[] master(int variant) throws IOException {
		int[] known = MASTERS.get(variant);
		if (known != null) {
			return known;
		}
		int style = variant / ROLES.length;
		int role = variant % ROLES.length;
		int[] plain;
		InputStream in = BadgeArt.class.getResourceAsStream("/arctic-agent/" + STYLES[style] + ".png");
		if (in == null) {
			throw new IOException("the agent jar has no " + STYLES[style] + ".png");
		}
		try {
			plain = decode(readAll(in, 1 << 20), MASTER);
		} finally {
			in.close();
		}
		int[] out = role == 0 ? plain : shift(plain, COLORS[role]);
		MASTERS.put(variant, out);
		return out;
	}

	// ---- the client's colour shift and Lanczos-3 downscale (BrandMark) ----------------------------

	static int[] shift(int[] src, int targetRgb) {
		float[] ref = hsv(REF_RGB >>> 16 & 255, REF_RGB >>> 8 & 255, REF_RGB & 255);
		float[] tgt = hsv(targetRgb >>> 16 & 255, targetRgb >>> 8 & 255, targetRgb & 255);
		float dH = tgt[0] - ref[0];
		float satScale = ref[1] > 1e-4f ? tgt[1] / ref[1] : 1f;
		satScale = Math.max(.5f, Math.min(1.6f, satScale));
		int[] out = new int[src.length];
		for (int i = 0; i < src.length; i++) {
			int p = src[i];
			int a = p >>> 24;
			if (a == 0) {
				out[i] = p;
				continue;
			}
			float[] hsv = hsv(p >>> 16 & 255, p >>> 8 & 255, p & 255);
			float h = hsv[0] + dH;
			if (h < 0f) {
				h += 360f;
			}
			if (h >= 360f) {
				h -= 360f;
			}
			out[i] = a << 24 | rgb(h, Math.min(1f, hsv[1] * satScale), hsv[2]);
		}
		return out;
	}

	private static float[] hsv(int r, int g, int b) {
		float rf = r / 255f, gf = g / 255f, bf = b / 255f;
		float max = Math.max(rf, Math.max(gf, bf)), min = Math.min(rf, Math.min(gf, bf));
		float d = max - min;
		float h = 0f;
		if (d > 0f) {
			if (max == rf) {
				h = 60f * (((gf - bf) / d) % 6f);
			} else if (max == gf) {
				h = 60f * ((bf - rf) / d + 2f);
			} else {
				h = 60f * ((rf - gf) / d + 4f);
			}
			if (h < 0f) {
				h += 360f;
			}
		}
		return new float[] {h, max == 0f ? 0f : d / max, max};
	}

	private static int rgb(float h, float s, float v) {
		float c = v * s, x = c * (1f - Math.abs(h / 60f % 2f - 1f)), m = v - c;
		float rf, gf, bf;
		if (h < 60f) {
			rf = c; gf = x; bf = 0f;
		} else if (h < 120f) {
			rf = x; gf = c; bf = 0f;
		} else if (h < 180f) {
			rf = 0f; gf = c; bf = x;
		} else if (h < 240f) {
			rf = 0f; gf = x; bf = c;
		} else if (h < 300f) {
			rf = x; gf = 0f; bf = c;
		} else {
			rf = c; gf = 0f; bf = x;
		}
		return clamp(Math.round((rf + m) * 255f)) << 16 | clamp(Math.round((gf + m) * 255f)) << 8 | clamp(Math.round((bf + m) * 255f));
	}

	private static int clamp(int n) {
		return n < 0 ? 0 : n > 255 ? 255 : n;
	}

	/** Separable Lanczos-3 with premultiplied alpha, colours kept inside the source's opaque range (no halo). */
	static int[] downscale(int[] src, int srcSize, int dstSize) {
		if (dstSize == srcSize) {
			return src;
		}
		int[] dst = new int[dstSize * dstSize];
		double scale = (double) srcSize / dstSize;
		double support = LANCZOS_A * Math.max(scale, 1.0);
		float[] range = opaqueRange(src);
		float[] tmp = new float[dstSize * srcSize * 4];
		for (int y = 0; y < srcSize; y++) {
			for (int x = 0; x < dstSize; x++) {
				double center = (x + 0.5) * scale - 0.5;
				float sr = 0, sg = 0, sb = 0, sa = 0, sw = 0;
				for (int i = (int) Math.floor(center - support), end = (int) Math.ceil(center + support); i <= end; i++) {
					float w = lanczos((float) ((i - center) / Math.max(scale, 1.0)));
					if (w == 0f) {
						continue;
					}
					int p = src[y * srcSize + Math.max(0, Math.min(srcSize - 1, i))];
					float a = (p >>> 24) / 255f;
					sr += ((p >>> 16) & 255) / 255f * a * w;
					sg += ((p >>> 8) & 255) / 255f * a * w;
					sb += (p & 255) / 255f * a * w;
					sa += a * w;
					sw += w;
				}
				int t = (y * dstSize + x) * 4;
				if (sw != 0f) {
					tmp[t] = sr / sw;
					tmp[t + 1] = sg / sw;
					tmp[t + 2] = sb / sw;
					tmp[t + 3] = sa / sw;
				}
			}
		}
		for (int x = 0; x < dstSize; x++) {
			for (int y = 0; y < dstSize; y++) {
				double center = (y + 0.5) * scale - 0.5;
				float sr = 0, sg = 0, sb = 0, sa = 0, sw = 0;
				for (int i = (int) Math.floor(center - support), end = (int) Math.ceil(center + support); i <= end; i++) {
					float w = lanczos((float) ((i - center) / Math.max(scale, 1.0)));
					if (w == 0f) {
						continue;
					}
					int t = (Math.max(0, Math.min(srcSize - 1, i)) * dstSize + x) * 4;
					sr += tmp[t] * w;
					sg += tmp[t + 1] * w;
					sb += tmp[t + 2] * w;
					sa += tmp[t + 3] * w;
					sw += w;
				}
				float r = 0, g = 0, b = 0, a = 0;
				if (sw != 0f) {
					a = sa / sw;
					if (a > 1e-8f) {
						r = sr / sw / a;
						g = sg / sw / a;
						b = sb / sw / a;
					}
					a = Math.max(0f, Math.min(1f, a));
				}
				if (a > 0f && range[6] > 0f) {
					r = Math.max(range[0], Math.min(range[3], r));
					g = Math.max(range[1], Math.min(range[4], g));
					b = Math.max(range[2], Math.min(range[5], b));
				}
				dst[y * dstSize + x] = clamp(Math.round(a * 255f)) << 24 | clamp(Math.round(r * 255f)) << 16
						| clamp(Math.round(g * 255f)) << 8 | clamp(Math.round(b * 255f));
			}
		}
		return dst;
	}

	private static float[] opaqueRange(int[] src) {
		float minR = 1f, minG = 1f, minB = 1f, maxR = 0f, maxG = 0f, maxB = 0f, any = 0f;
		for (int p : src) {
			if ((p >>> 24) == 0) {
				continue;
			}
			float r = ((p >>> 16) & 255) / 255f, g = ((p >>> 8) & 255) / 255f, b = (p & 255) / 255f;
			minR = any == 0f ? r : Math.min(minR, r);
			minG = any == 0f ? g : Math.min(minG, g);
			minB = any == 0f ? b : Math.min(minB, b);
			maxR = any == 0f ? r : Math.max(maxR, r);
			maxG = any == 0f ? g : Math.max(maxG, g);
			maxB = any == 0f ? b : Math.max(maxB, b);
			any = 1f;
		}
		return new float[] {minR, minG, minB, maxR, maxG, maxB, any};
	}

	private static float lanczos(float x) {
		x = Math.abs(x);
		if (x < 1e-8f) {
			return 1f;
		}
		if (x >= LANCZOS_A) {
			return 0f;
		}
		double px = Math.PI * x;
		double pa = px / LANCZOS_A;
		return (float) (Math.sin(px) / px * Math.sin(pa) / pa);
	}

	// ---- the 1.13+ font sheet --------------------------------------------------------------------

	/** Texture pixels per font unit of the 1.13+ glyphs (sharp at GUI scale 4, the 1080p default). */
	static final int SHEET_SCALE = 4;

	/**
	 * One row of glyph cells, one per variant: the badge ({@code size} units square) at the left of a
	 * cell one unit wider, whose last column has one invisible (alpha 1) pixel. The game makes a bitmap
	 * glyph's advance its last used column plus one unit, so the name starts {@link #advance} units
	 * after the badge's left edge, as in the client; fonts draw with an alpha cut-off, so that pixel
	 * never shows.
	 */
	static int[] sheet(boolean tab) throws IOException {
		int side = size(tab) * SHEET_SCALE;
		int cell = side + SHEET_SCALE;
		int width = cell * variants();
		int[] out = new int[width * side];
		for (int v = 0; v < variants(); v++) {
			int[] badge = downscale(master(v), MASTER, side);
			for (int y = 0; y < side; y++) {
				System.arraycopy(badge, y * side, out, y * width + v * cell, side);
			}
			out[(side - 1) * width + v * cell + cell - 1] = 0x01FFFFFF;
		}
		return out;
	}

	static int sheetWidth(boolean tab) {
		return (size(tab) + 1) * SHEET_SCALE * variants();
	}

	static int sheetHeight(boolean tab) {
		return size(tab) * SHEET_SCALE;
	}

	// ---- PNG --------------------------------------------------------------------------------------

	/** An 8-bit RGBA (or RGB), non-interlaced PNG of the given square size, as ARGB pixels. */
	static int[] decode(byte[] png, int size) throws IOException {
		if (png.length < 33 || (png[0] & 0xff) != 0x89 || png[1] != 'P' || png[2] != 'N' || png[3] != 'G') {
			throw new IOException("not a PNG");
		}
		int at = 8;
		int width = -1, height = -1, channels = 0;
		ByteArrayOutputStream idat = new ByteArrayOutputStream();
		while (at + 8 <= png.length) {
			int length = int32(png, at);
			String type = new String(png, at + 4, 4, ASCII);
			int data = at + 8;
			if (length < 0 || data + length > png.length) {
				throw new IOException("PNG chunk out of bounds");
			}
			if (type.equals("IHDR")) {
				width = int32(png, data);
				height = int32(png, data + 4);
				int depth = png[data + 8], color = png[data + 9], interlace = png[data + 12];
				if (depth != 8 || interlace != 0 || color != 6 && color != 2) {
					throw new IOException("unsupported PNG (depth " + depth + ", colour type " + color + ", interlace " + interlace + ")");
				}
				channels = color == 6 ? 4 : 3;
			} else if (type.equals("IDAT")) {
				idat.write(png, data, length);
			} else if (type.equals("IEND")) {
				break;
			}
			at = data + length + 4;
		}
		if (width != size || height != size) {
			throw new IOException("PNG is " + width + "x" + height + ", not " + size + "x" + size);
		}
		int stride = width * channels;
		byte[] raw = new byte[(stride + 1) * height];
		Inflater inflater = new Inflater();
		try {
			inflater.setInput(idat.toByteArray());
			int n = 0;
			while (n < raw.length && !inflater.finished()) {
				int got = inflater.inflate(raw, n, raw.length - n);
				if (got == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
					break;
				}
				n += got;
			}
			if (n != raw.length) {
				throw new IOException("PNG data too short");
			}
		} catch (DataFormatException e) {
			throw new IOException("PNG data: " + e.getMessage());
		} finally {
			inflater.end();
		}
		byte[] prev = new byte[stride];
		byte[] line = new byte[stride];
		int[] out = new int[width * height];
		for (int y = 0; y < height; y++) {
			int filter = raw[y * (stride + 1)];
			System.arraycopy(raw, y * (stride + 1) + 1, line, 0, stride);
			for (int i = 0; i < stride; i++) {
				int a = i >= channels ? line[i - channels] & 0xff : 0;
				int b = prev[i] & 0xff;
				int c = i >= channels ? prev[i - channels] & 0xff : 0;
				int x = line[i] & 0xff;
				switch (filter) {
				case 0:
					break;
				case 1:
					x += a;
					break;
				case 2:
					x += b;
					break;
				case 3:
					x += (a + b) >>> 1;
					break;
				case 4:
					int p = a + b - c, pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
					x += pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
					break;
				default:
					throw new IOException("bad PNG filter " + filter);
				}
				line[i] = (byte) x;
			}
			for (int px = 0; px < width; px++) {
				int o = px * channels;
				int alpha = channels == 4 ? line[o + 3] & 0xff : 255;
				out[y * width + px] = alpha << 24 | (line[o] & 0xff) << 16 | (line[o + 1] & 0xff) << 8 | (line[o + 2] & 0xff);
			}
			byte[] t = prev;
			prev = line;
			line = t;
		}
		return out;
	}

	/** ARGB pixels as an 8-bit RGBA PNG (no filters). */
	static byte[] encode(int[] argb, int width, int height) {
		byte[] raw = new byte[(width * 4 + 1) * height];
		int at = 0;
		for (int y = 0; y < height; y++) {
			raw[at++] = 0;
			for (int x = 0; x < width; x++) {
				int p = argb[y * width + x];
				raw[at++] = (byte) (p >>> 16);
				raw[at++] = (byte) (p >>> 8);
				raw[at++] = (byte) p;
				raw[at++] = (byte) (p >>> 24);
			}
		}
		Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
		ByteArrayOutputStream z = new ByteArrayOutputStream();
		try {
			deflater.setInput(raw);
			deflater.finish();
			byte[] buf = new byte[8192];
			while (!deflater.finished()) {
				z.write(buf, 0, deflater.deflate(buf));
			}
		} finally {
			deflater.end();
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			out.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
			ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
			DataOutputStream d = new DataOutputStream(ihdr);
			d.writeInt(width);
			d.writeInt(height);
			d.write(new byte[] {8, 6, 0, 0, 0});
			chunk(out, "IHDR", ihdr.toByteArray());
			chunk(out, "IDAT", z.toByteArray());
			chunk(out, "IEND", new byte[0]);
		} catch (IOException impossible) {
			throw new IllegalStateException(impossible);
		}
		return out.toByteArray();
	}

	private static void chunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
		DataOutputStream d = new DataOutputStream(out);
		d.writeInt(data.length);
		byte[] t = type.getBytes(ASCII);
		d.write(t);
		d.write(data);
		CRC32 crc = new CRC32();
		crc.update(t);
		crc.update(data);
		d.writeInt((int) crc.getValue());
	}

	private static int int32(byte[] b, int at) {
		return (b[at] & 0xff) << 24 | (b[at + 1] & 0xff) << 16 | (b[at + 2] & 0xff) << 8 | (b[at + 3] & 0xff);
	}

	static byte[] readAll(InputStream in, int max) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[8192];
		int n;
		while ((n = in.read(buf)) > 0) {
			out.write(buf, 0, n);
			if (out.size() > max) {
				throw new IOException("more than " + max + " bytes");
			}
		}
		return out.toByteArray();
	}
}
