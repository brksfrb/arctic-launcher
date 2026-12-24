package com.arcticlauncher.client.feature;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.gfx.RenderWork;

/**
 * Opens the OS native open-file dialog asynchronously without touching {@code java.awt.Desktop}
 * or {@code FileDialog} (the game runs Java without AWT desktop integration).
 */
public final class FilePicker {
	private static final int DIALOG_TIMEOUT_MIN = 5;
	private static final AtomicBoolean OPEN = new AtomicBoolean(false);

	private FilePicker() {}

	/**
	 * Prompt the user to pick one file matching {@code extensions} (e.g. {@code "mp3"}, {@code "wav"}),
	 * delivering the result on the render thread via {@link RenderWork#post(Runnable)}.
	 * Runs {@code onUnavailable} if the OS has no supported file picker tool installed.
	 */
	public static void pickFile(
			final String title,
			final String filterLabel,
			final File initialDir,
			final String[] extensions,
			final Consumer<File> onPicked,
			final Runnable onUnavailable) {
		if (onPicked == null || !OPEN.compareAndSet(false, true)) {
			return;
		}
		Thread worker = new Thread(() -> {
			try {
				Result result = pickBlocking(title, filterLabel, initialDir, extensions);
				if (result.unavailable) {
					if (onUnavailable != null) {
						RenderWork.post(onUnavailable);
					}
				} else if (result.file != null) {
					final File chosen = result.file;
					RenderWork.post(() -> onPicked.accept(chosen));
				}
			} catch (Exception e) {
				if (ArcticClient.platform() != null) {
					ArcticClient.platform().log(true, "file picker: " + e.getMessage());
				}
			} finally {
				OPEN.set(false);
			}
		}, "Arctic File Picker");
		worker.setDaemon(true);
		worker.start();
	}

	/**
	 * Prompt the user to pick a directory, delivering the result on the render thread
	 * via {@link RenderWork#post(Runnable)}.
	 */
	public static void pickFolder(
			final String title,
			final File initialDir,
			final Consumer<File> onPicked,
			final Runnable onUnavailable) {
		if (onPicked == null || !OPEN.compareAndSet(false, true)) {
			return;
		}
		Thread worker = new Thread(() -> {
			try {
				Result result = pickFolderBlocking(title, initialDir);
				if (result.unavailable) {
					if (onUnavailable != null) {
						RenderWork.post(onUnavailable);
					}
				} else if (result.file != null) {
					final File chosen = result.file;
					RenderWork.post(() -> onPicked.accept(chosen));
				}
			} catch (Exception e) {
				if (ArcticClient.platform() != null) {
					ArcticClient.platform().log(true, "folder picker: " + e.getMessage());
				}
			} finally {
				OPEN.set(false);
			}
		}, "Arctic Folder Picker");
		worker.setDaemon(true);
		worker.start();
	}

	static Result pickFolderBlocking(String title, File initialDir) throws IOException, InterruptedException {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (os.contains("win")) {
			return pickFolderWindows(title, initialDir);
		}
		if (os.contains("mac")) {
			return pickFolderMac(title);
		}
		return pickFolderLinux(title, initialDir);
	}

	private static Result pickFolderLinux(String title, File initialDir) throws IOException, InterruptedException {
		File zenity = findTool("zenity");
		if (zenity != null) {
			List<String> cmd = new ArrayList<>();
			cmd.add(zenity.getAbsolutePath());
			cmd.add("--file-selection");
			cmd.add("--directory");
			if (title != null && !title.isEmpty()) {
				cmd.add("--title=" + title);
			}
			if (initialDir != null && initialDir.isDirectory()) {
				cmd.add("--filename=" + initialDir.getAbsolutePath() + File.separator);
			}
			return parseToolOutput(runTool(cmd));
		}
		File kdialog = findTool("kdialog");
		if (kdialog != null) {
			List<String> cmd = new ArrayList<>();
			cmd.add(kdialog.getAbsolutePath());
			cmd.add("--getexistingdirectory");
			cmd.add(initialDir != null && initialDir.isDirectory() ? initialDir.getAbsolutePath() : System.getProperty("user.home", "."));
			if (title != null && !title.isEmpty()) {
				cmd.add("--title");
				cmd.add(title);
			}
			return parseToolOutput(runTool(cmd));
		}
		return Result.noPicker();
	}

	private static Result pickFolderMac(String title) throws IOException, InterruptedException {
		File osascript = findTool("osascript");
		if (osascript == null) {
			return Result.noPicker();
		}
		String prompt = title == null ? "" : title.replace("\\", "\\\\").replace("\"", "\\\"");
		String script = "POSIX path of (choose folder with prompt \"" + prompt + "\")"; // i18n-ignore
		return parseToolOutput(runTool(java.util.Arrays.asList(osascript.getAbsolutePath(), "-e", script)));
	}

	private static Result pickFolderWindows(String title, File initialDir) throws IOException, InterruptedException {
		File out = File.createTempFile("arctic-pick-dir-", ".txt");
		File script = File.createTempFile("arctic-pick-dir-", ".vbs");
		try {
			String psTitle = psSingleQuote(title == null ? "" : title);
			String psOut = psSingleQuote(out.getAbsolutePath());
			String psInit = (initialDir != null && initialDir.isDirectory())
					? "$d.SelectedPath = '" + psSingleQuote(initialDir.getAbsolutePath()) + "'; " : ""; // i18n-ignore
			String psBody = "Add-Type -AssemblyName System.Windows.Forms; " // i18n-ignore
					+ "$d = New-Object System.Windows.Forms.FolderBrowserDialog; " // i18n-ignore
					+ "$d.Description = '" + psTitle + "'; " // i18n-ignore
					+ "$d.UseDescriptionForTitle = $true; " // i18n-ignore
					+ psInit
					+ "$f = New-Object System.Windows.Forms.Form -Property @{ TopMost = $true }; " // i18n-ignore
					+ "try { if ($d.ShowDialog($f) -eq [System.Windows.Forms.DialogResult]::OK) { " // i18n-ignore
					+ "[System.IO.File]::WriteAllText('" + psOut + "', $d.SelectedPath, [System.Text.Encoding]::UTF8) } } " // i18n-ignore
					+ "finally { $f.Dispose() }"; // i18n-ignore
			String encoded = Base64.getEncoder().encodeToString(psBody.getBytes(StandardCharsets.UTF_16LE));
			String vbs = buildWindowsVbs("powershell -NoProfile -NonInteractive -STA -EncodedCommand " + encoded); // i18n-ignore
			byte[] text = vbs.getBytes(StandardCharsets.UTF_16LE);
			byte[] withBom = new byte[text.length + 2];
			withBom[0] = (byte) 0xFF;
			withBom[1] = (byte) 0xFE;
			System.arraycopy(text, 0, withBom, 2, text.length);
			Files.write(script.toPath(), withBom);
			Process p = new ProcessBuilder("wscript", "//B", "//Nologo", script.getAbsolutePath())
					.redirectErrorStream(true).start();
			if (!p.waitFor(DIALOG_TIMEOUT_MIN, TimeUnit.MINUTES)) {
				p.destroyForcibly();
				return Result.cancelled();
			}
			String raw = out.isFile() ? new String(Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8) : "";
			return parsePickedPath(raw);
		} finally {
			if (!out.delete()) {
				out.deleteOnExit();
			}
			if (!script.delete()) {
				script.deleteOnExit();
			}
		}
	}

	static final class Result {
		final File file;
		final boolean unavailable;

		private Result(File file, boolean unavailable) {
			this.file = file;
			this.unavailable = unavailable;
		}

		static Result picked(File file) {
			return new Result(file, false);
		}

		static Result cancelled() {
			return new Result(null, false);
		}

		static Result noPicker() {
			return new Result(null, true);
		}
	}

	static Result pickBlocking(String title, String filterLabel, File initialDir, String[] extensions)
			throws IOException, InterruptedException {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (os.contains("win")) {
			return pickWindows(title, filterLabel, initialDir, extensions);
		}
		if (os.contains("mac")) {
			return pickMac(title);
		}
		return pickLinux(title, filterLabel, initialDir, extensions);
	}

	private static Result pickLinux(String title, String filterLabel, File initialDir, String[] extensions)
			throws IOException, InterruptedException {
		File zenity = findTool("zenity");
		if (zenity != null) {
			List<String> cmd = new ArrayList<>();
			cmd.add(zenity.getAbsolutePath());
			cmd.add("--file-selection");
			if (title != null && !title.isEmpty()) {
				cmd.add("--title=" + title);
			}
			if (initialDir != null && initialDir.isDirectory()) {
				cmd.add("--filename=" + initialDir.getAbsolutePath() + File.separator);
			}
			String zenityFilter = buildZenityFilter(filterLabel, extensions);
			if (!zenityFilter.isEmpty()) {
				cmd.add("--file-filter=" + zenityFilter);
			}
			cmd.add("--file-filter=*");
			return parseToolOutput(runTool(cmd));
		}
		File kdialog = findTool("kdialog");
		if (kdialog != null) {
			List<String> cmd = new ArrayList<>();
			cmd.add(kdialog.getAbsolutePath());
			cmd.add("--getopenfilename");
			cmd.add(initialDir != null && initialDir.isDirectory() ? initialDir.getAbsolutePath() : System.getProperty("user.home", "."));
			String patterns = buildGlobList(extensions);
			if (!patterns.isEmpty()) {
				cmd.add(patterns);
			}
			if (title != null && !title.isEmpty()) {
				cmd.add("--title");
				cmd.add(title);
			}
			return parseToolOutput(runTool(cmd));
		}
		return Result.noPicker();
	}

	private static Result pickMac(String title) throws IOException, InterruptedException {
		File osascript = findTool("osascript");
		if (osascript == null) {
			return Result.noPicker();
		}
		String prompt = title == null ? "" : title.replace("\\", "\\\\").replace("\"", "\\\"");
		String script = "POSIX path of (choose file with prompt \"" + prompt + "\")"; // i18n-ignore
		return parseToolOutput(runTool(java.util.Arrays.asList(osascript.getAbsolutePath(), "-e", script)));
	}

	private static Result pickWindows(String title, String filterLabel, File initialDir, String[] extensions)
			throws IOException, InterruptedException {
		File out = File.createTempFile("arctic-pick-", ".txt");
		File script = File.createTempFile("arctic-pick-", ".vbs");
		try {
			String initPath = (initialDir != null && initialDir.isDirectory()) ? initialDir.getAbsolutePath() : null;
			String ps = buildWindowsCommand(title, filterLabel, initPath, extensions, out.getAbsolutePath());
			String vbs = buildWindowsVbs(ps);
			byte[] text = vbs.getBytes(StandardCharsets.UTF_16LE);
			byte[] withBom = new byte[text.length + 2];
			withBom[0] = (byte) 0xFF;
			withBom[1] = (byte) 0xFE;
			System.arraycopy(text, 0, withBom, 2, text.length);
			Files.write(script.toPath(), withBom);
			Process p = new ProcessBuilder("wscript", "//B", "//Nologo", script.getAbsolutePath())
					.redirectErrorStream(true).start();
			if (!p.waitFor(DIALOG_TIMEOUT_MIN, TimeUnit.MINUTES)) {
				p.destroyForcibly();
				return Result.cancelled();
			}
			String raw = out.isFile() ? new String(Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8) : "";
			return parsePickedPath(raw);
		} finally {
			if (!out.delete()) {
				out.deleteOnExit();
			}
			if (!script.delete()) {
				script.deleteOnExit();
			}
		}
	}

	static String buildWindowsPowerShellScript(
			String title, String filterLabel, String initialDirPath, String[] extensions, String outPath) {
		String psFilter = psSingleQuote(buildWindowsFilter(filterLabel, extensions));
		String psTitle = psSingleQuote(title == null ? "" : title);
		String psOut = psSingleQuote(outPath == null ? "" : outPath);
		String psInit = (initialDirPath != null && !initialDirPath.isEmpty())
				? "$d.InitialDirectory = '" + psSingleQuote(initialDirPath) + "'; " : ""; // i18n-ignore
		return "Add-Type -AssemblyName System.Windows.Forms; " // i18n-ignore
				+ "$d = New-Object System.Windows.Forms.OpenFileDialog; " // i18n-ignore
				+ "$d.Title = '" + psTitle + "'; "
				+ "$d.Filter = '" + psFilter + "'; " // i18n-ignore
				+ psInit
				+ "$f = New-Object System.Windows.Forms.Form -Property @{ TopMost = $true }; " // i18n-ignore
				+ "try { if ($d.ShowDialog($f) -eq [System.Windows.Forms.DialogResult]::OK) { " // i18n-ignore
				+ "[System.IO.File]::WriteAllText('" + psOut + "', $d.FileName, [System.Text.Encoding]::UTF8) } } " // i18n-ignore
				+ "finally { $f.Dispose() }"; // i18n-ignore
	}

	static String buildWindowsCommand(
			String title, String filterLabel, String initialDirPath, String[] extensions, String outPath) {
		String psBody = buildWindowsPowerShellScript(title, filterLabel, initialDirPath, extensions, outPath);
		String encoded = Base64.getEncoder().encodeToString(psBody.getBytes(StandardCharsets.UTF_16LE));
		return "powershell -NoProfile -NonInteractive -STA -EncodedCommand " + encoded; // i18n-ignore
	}

	static String buildWindowsVbs(String command) {
		String escaped = (command == null ? "" : command).replace("\"", "\"\"");
		return "WScript.Quit CreateObject(\"WScript.Shell\").Run(\"" + escaped + "\", 0, True)\r\n"; // i18n-ignore
	}

	private static String psSingleQuote(String value) {
		return value.replace("'", "''");
	}

	private static String runTool(List<String> command) throws IOException, InterruptedException {
		Process p = new ProcessBuilder(command).start();
		Thread errDrain = new Thread(() -> {
			try (InputStream err = p.getErrorStream()) {
				byte[] skip = new byte[512];
				while (err.read(skip) >= 0) {
					// discard GTK/dialog stderr chatter without blocking stdout
				}
			} catch (IOException ignored) {
			}
		}, "Arctic Picker Err");
		errDrain.setDaemon(true);
		errDrain.start();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[1024];
		try (InputStream in = p.getInputStream()) {
			int n;
			while ((n = in.read(buf)) >= 0) {
				out.write(buf, 0, n);
			}
		}
		if (!p.waitFor(DIALOG_TIMEOUT_MIN, TimeUnit.MINUTES)) {
			p.destroyForcibly();
			return null;
		}
		if (p.exitValue() != 0) {
			return null;
		}
		return new String(out.toByteArray(), StandardCharsets.UTF_8);
	}

	static Result parseToolOutput(String raw) {
		return parsePickedPath(raw);
	}

	static Result parsePickedPath(String raw) {
		if (raw == null) {
			return Result.cancelled();
		}
		String trimmed = raw.trim();
		if (trimmed.startsWith("\uFEFF")) {
			trimmed = trimmed.substring(1).trim();
		}
		if (trimmed.isEmpty()) {
			return Result.cancelled();
		}
		int newline = trimmed.indexOf('\n');
		if (newline >= 0) {
			trimmed = trimmed.substring(0, newline).trim();
		}
		return trimmed.isEmpty() ? Result.cancelled() : Result.picked(new File(trimmed));
	}

	static String buildZenityFilter(String label, String[] extensions) {
		String globs = buildGlobList(extensions);
		if (globs.isEmpty()) {
			return "";
		}
		String prefix = (label == null || label.isEmpty()) ? globs : label;
		return prefix + " | " + globs;
	}

	static String buildWindowsFilter(String label, String[] extensions) {
		if (extensions == null || extensions.length == 0) {
			return "*.*|*.*";
		}
		StringBuilder semicolon = new StringBuilder();
		for (String ext : extensions) {
			String clean = cleanExt(ext);
			if (clean == null) {
				continue;
			}
			if (semicolon.length() > 0) {
				semicolon.append(';');
			}
			semicolon.append("*.").append(clean);
		}
		if (semicolon.length() == 0) {
			return "*.*|*.*";
		}
		String prefix = (label == null || label.isEmpty()) ? semicolon.toString() : label;
		return prefix + "|" + semicolon + "|*.*|*.*";
	}

	static String buildGlobList(String[] extensions) {
		if (extensions == null || extensions.length == 0) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (String ext : extensions) {
			String clean = cleanExt(ext);
			if (clean == null) {
				continue;
			}
			if (sb.length() > 0) {
				sb.append(' ');
			}
			sb.append("*.").append(clean.toLowerCase(Locale.ROOT));
			sb.append(" *.").append(clean.toUpperCase(Locale.ROOT));
		}
		return sb.toString();
	}

	private static String cleanExt(String ext) {
		if (ext == null) {
			return null;
		}
		String clean = ext.trim();
		if (clean.startsWith(".")) {
			clean = clean.substring(1);
		}
		return clean.isEmpty() ? null : clean;
	}

	private static File findTool(String name) {
		String pathEnv = System.getenv("PATH");
		if (pathEnv != null && !pathEnv.isEmpty()) {
			for (String dir : pathEnv.split(File.pathSeparator)) {
				if (dir.isEmpty()) {
					continue;
				}
				File f = new File(dir, name);
				if (f.isFile() && f.canExecute()) {
					return f;
				}
			}
		}
		for (String known : new String[] {"/usr/bin", "/bin", "/usr/local/bin", "/opt/homebrew/bin"}) {
			File f = new File(known, name);
			if (f.isFile() && f.canExecute()) {
				return f;
			}
		}
		return null;
	}
}
