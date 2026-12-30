package com.arcticlauncher.client.looks;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Skin files on this device, for adding one from inside the game (which has no file dialog on any
 * version): the .png skins in the usual places (Downloads, Desktop, Pictures, the game folder), newest
 * first, and the checks a file must pass, the same as the launcher's library makes.
 */
public final class SkinFiles {
	/** Largest skin file accepted (HD skins go up to 512×512); the launcher's and the server's limit. */
	public static final int MAX_BYTES = 1024 * 1024;
	private static final int MAX_FOUND = 40;
	private static final int MAX_LISTED = 2000;

	private SkinFiles() {}

	/** The skin-sized .png files in the folders people keep skins in, newest first. Reads only file headers. */
	public static List<File> find(File gameDir) {
		List<File> folders = new ArrayList<File>();
		String home = System.getProperty("user.home");
		if (home != null && !home.isEmpty()) {
			for (String name : new String[] {"Downloads", "Desktop", "Pictures"}) { // i18n-ignore: folder names on disk
				folders.add(new File(home, name));
			}
		}
		// A phone's shared storage.
		folders.add(new File("/storage/emulated/0/Download"));
		folders.add(new File("/storage/emulated/0/Pictures"));
		if (gameDir != null) {
			folders.add(gameDir);
			folders.add(new File(gameDir, "skins"));
		}
		List<File> found = new ArrayList<File>();
		for (File folder : folders) {
			File[] files;
			try {
				files = folder.listFiles();
			} catch (SecurityException e) {
				files = null;
			}
			if (files == null) {
				continue;
			}
			for (int i = 0; i < files.length && i < MAX_LISTED; i++) {
				File f = files[i];
				if (f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".png") && f.isFile() && f.length() <= MAX_BYTES && isSkin(header(f))) {
					found.add(f);
				}
			}
		}
		Collections.sort(found, new Comparator<File>() {
			@Override
			public int compare(File a, File b) {
				return Long.compare(b.lastModified(), a.lastModified());
			}
		});
		return found.size() > MAX_FOUND ? new ArrayList<File>(found.subList(0, MAX_FOUND)) : found;
	}

	/** A skin file's bytes; an {@link IOException} whose message is a text key when it isn't one. */
	public static byte[] read(File file) throws IOException {
		if (file == null || !file.isFile()) {
			throw new IOException("looks.no_such_file");
		}
		if (file.length() > MAX_BYTES) {
			throw new IOException("looks.not_a_skin_file");
		}
		byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
		if (!isSkin(bytes)) {
			throw new IOException("looks.not_a_skin_file");
		}
		return bytes;
	}

	/** A PNG of skin size (64×64 up to 512×512, or the old half-height layout), by its header. */
	public static boolean isSkin(byte[] png) {
		return Looks.fitsTexture(png, false);
	}

	/** Slim skins leave the outer arm columns transparent (the launcher's guess). False for anything unreadable. */
	public static boolean guessSlim(byte[] png) {
		Pixels p = isSkin(png) ? Pixels.decode(png) : null;
		// Legacy (half-height) skins have no slim variant. HD skins check the whole block of pixels the 64-wide
		// coordinates (54, 20) and (55, 31) cover.
		if (p == null || p.width < 64 || p.height != p.width) {
			return false;
		}
		int s = p.width / 64;
		return clear(p, 54, 20, s) && clear(p, 55, 31, s);
	}

	private static boolean clear(Pixels p, int bx, int by, int s) {
		for (int y = by * s; y < (by + 1) * s; y++) {
			for (int x = bx * s; x < (bx + 1) * s; x++) {
				if (p.argb[y * p.width + x] >>> 24 != 0) {
					return false;
				}
			}
		}
		return true;
	}

	/** A name for a file: its name without ".png", cut to what a skin name may be. */
	public static String nameOf(File file) {
		String name = file.getName();
		int dot = name.lastIndexOf('.');
		name = (dot > 0 ? name.substring(0, dot) : name).replace('_', ' ').replace('-', ' ').trim();
		return name.length() > SkinNames.MAX ? name.substring(0, SkinNames.MAX) : name;
	}

	/** Best starting directory for picking a skin file interactively. */
	public static File initialBrowseDir(File gameDir) {
		if (gameDir != null) {
			File skins = new File(gameDir, "skins");
			if (skins.isDirectory()) {
				return skins;
			}
		}
		String home = System.getProperty("user.home");
		if (home != null && !home.isEmpty()) {
			File downloads = new File(home, "Downloads"); // i18n-ignore: standard folder name
			if (downloads.isDirectory()) {
				return downloads;
			}
		}
		return gameDir;
	}

	private static byte[] header(File f) {
		byte[] head = new byte[24];
		try (InputStream in = new FileInputStream(f)) {
			int n = 0;
			while (n < head.length) {
				int got = in.read(head, n, head.length - n);
				if (got < 0) {
					return null;
				}
				n += got;
			}
			return head;
		} catch (IOException | SecurityException e) {
			return null;
		}
	}
}
