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
	/** Largest skin file accepted (real skins are a few KB); the launcher's limit. */
	public static final int MAX_BYTES = 256 * 1024;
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

	/** A PNG of skin size (64×64, or the old 64×32), by its header. */
	public static boolean isSkin(byte[] png) {
		return Looks.fitsTexture(png, false);
	}

	/** Slim skins leave the outer arm columns transparent (the launcher's guess). False for anything unreadable. */
	public static boolean guessSlim(byte[] png) {
		Pixels p = isSkin(png) ? Pixels.decode(png) : null;
		if (p == null || p.width != 64 || p.height != 64) {
			return false;
		}
		return p.argb[20 * 64 + 54] >>> 24 == 0 && p.argb[31 * 64 + 55] >>> 24 == 0;
	}

	/** A name for a file: its name without ".png", cut to what a skin name may be. */
	public static String nameOf(File file) {
		String name = file.getName();
		int dot = name.lastIndexOf('.');
		name = (dot > 0 ? name.substring(0, dot) : name).replace('_', ' ').replace('-', ' ').trim();
		return name.length() > SkinNames.MAX ? name.substring(0, SkinNames.MAX) : name;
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
