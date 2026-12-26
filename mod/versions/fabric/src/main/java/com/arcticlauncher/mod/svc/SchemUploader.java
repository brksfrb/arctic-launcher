package com.arcticlauncher.mod.svc;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.feature.FilePicker;
import com.arcticlauncher.client.gfx.RenderWork;
import com.arcticlauncher.client.notice.Notices;
import net.minecraft.client.Minecraft;
import net.minecraft.network.Connection;

/**
 * Uploads a local Sponge {@code .schem} file to a server that announced {@code arctic:schem}.
 * Wire format per chunk (big-endian):
 * {@code [transfer_id: u32][chunk_idx: u16][total_chunks: u16][name_len: u16][name_utf8][payload_bytes]}.
 */
public final class SchemUploader {
	private static final int CHUNK_SIZE = 24_576;
	private static final int MAX_BYTES = 8 * 1024 * 1024;
	private static final int MAX_CHUNKS = 350;
	private static final int MAX_NAME_BYTES = 128;

	private SchemUploader() {}

	public static boolean available() {
		return Greeter.schemConnection() != null;
	}

	public static void pickAndUpload() {
		pickAndUpload(null);
	}

	public static void pickAndUpload(final Runnable onSent) {
		if (!available()) {
			Notices.post(Lang.t("platform.schem_failed"), Lang.t("platform.schem_unsupported"));
			return;
		}
		FilePicker.pickFile(
				Lang.t("platform.choose_schematic"),
				"Schematic (*.schem, *.litematic)", // i18n-ignore
				null,
				new String[] { "schem", "litematic" },
				file -> uploadFile(file, onSent),
				() -> Notices.post(Lang.t("platform.schem_failed"), Lang.t("platform.no_file_picker")));
	}

	public static void uploadFile(final File file) {
		uploadFile(file, null);
	}

	public static void uploadFile(final File file, final Runnable onSent) {
		if (file == null || !file.isFile()) {
			return;
		}
		final Connection conn = Greeter.schemConnection();
		if (conn == null) {
			Notices.post(Lang.t("platform.schem_failed"), Lang.t("platform.schem_unsupported"));
			return;
		}
		Thread worker = new Thread(() -> {
			try {
				byte[] raw = Files.readAllBytes(file.toPath());
				boolean isLitematic = file.getName().toLowerCase(Locale.ROOT).endsWith(".litematic");
				if (isLitematic) {
					raw = com.arcticlauncher.client.feature.LitematicToSchem.convert(raw);
				}
				if (raw.length == 0 || raw.length > MAX_BYTES) {
					RenderWork.post(() -> Notices.post(Lang.t("platform.schem_failed"), Lang.t("platform.schem_too_large")));
					return;
				}
				int totalChunks = (raw.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
				if (totalChunks > MAX_CHUNKS) {
					RenderWork.post(() -> Notices.post(Lang.t("platform.schem_failed"), Lang.t("platform.schem_too_large")));
					return;
				}
				String name = sanitizeName(file.getName());
				saveToSchematicsFolder(file, name, raw);
				byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
				if (nameBytes.length > MAX_NAME_BYTES) {
					nameBytes = java.util.Arrays.copyOf(nameBytes, MAX_NAME_BYTES);
				}
				int transferId = ThreadLocalRandom.current().nextInt();
				if (transferId == 0) {
					transferId = 1;
				}
				final List<byte[]> packets = new ArrayList<>(totalChunks);
				for (int idx = 0; idx < totalChunks; idx++) {
					int offset = idx * CHUNK_SIZE;
					int len = Math.min(CHUNK_SIZE, raw.length - offset);
					byte[] nb = (idx == 0) ? nameBytes : new byte[0];
					ByteBuffer buf = ByteBuffer.allocate(10 + nb.length + len).order(ByteOrder.BIG_ENDIAN);
					buf.putInt(transferId);
					buf.putShort((short) idx);
					buf.putShort((short) totalChunks);
					buf.putShort((short) nb.length);
					buf.put(nb);
					buf.put(raw, offset, len);
					packets.add(buf.array());
				}
				final String displayName = name;
				RenderWork.post(() -> {
					if (!conn.isConnected()) {
						return;
					}
					for (byte[] pkt : packets) {
						conn.send(SvcPayload.schem(pkt).toPacket());
					}
					Notices.post(Lang.t("platform.uploading_schematic"), displayName);
					if (onSent != null) {
						onSent.run();
					}
				});
			} catch (Exception e) {
				final String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
				RenderWork.post(() -> Notices.post(Lang.t("platform.schem_failed"), msg));
			}
		}, "Arctic Schem Upload"); // i18n-ignore
		worker.setDaemon(true);
		worker.start();
	}

	private static void saveToSchematicsFolder(File source, String name, byte[] raw) {
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc == null || mc.gameDirectory == null) {
				return;
			}
			Path dir = new File(mc.gameDirectory, "schematics").toPath().normalize();
			Files.createDirectories(dir);
			Path target = dir.resolve(name).normalize();
			if (!target.startsWith(dir)) {
				return;
			}
			if (Files.exists(target)) {
				try {
					if (Files.isSameFile(source.toPath(), target)) {
						return;
					}
				} catch (Exception ignored) {
				}
			}
			Files.write(target, raw);
		} catch (Exception ignored) {
		}
	}

	private static String sanitizeName(String raw) {
		if (raw == null || raw.isEmpty()) {
			return "schematic.schem"; // i18n-ignore
		}
		String clean = raw.replace('\\', '/');
		int slash = clean.lastIndexOf('/');
		if (slash >= 0) {
			clean = clean.substring(slash + 1);
		}
		clean = clean.replaceAll("[^A-Za-z0-9._ -]", "_").trim();
		if (clean.isEmpty()) {
			return "schematic.schem"; // i18n-ignore
		}
		String lower = clean.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".litematic")) {
			clean = clean.substring(0, clean.length() - ".litematic".length()) + ".schem";
		} else if (!lower.endsWith(".schem")) {
			clean = clean + ".schem";
		}
		return clean;
	}
}
