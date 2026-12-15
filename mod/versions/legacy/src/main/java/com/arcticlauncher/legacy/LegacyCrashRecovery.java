package com.arcticlauncher.legacy;

import com.arcticlauncher.client.CrashRecovery;
import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.crash.CrashException;
import net.minecraft.util.crash.CrashReport;

/** The game's side of {@link CrashRecovery}: the crash report the game itself would have written. */
public final class LegacyCrashRecovery implements CrashRecovery.Game {
	private static final LegacyCrashRecovery INSTANCE = new LegacyCrashRecovery();

	private LegacyCrashRecovery() {}

	public static boolean recover(Throwable error) {
		return CrashRecovery.recover(error, INSTANCE);
	}

	@Override
	public String writeReport(Throwable error) throws IOException {
		MinecraftClient mc = MinecraftClient.getInstance();
		CrashReport report = error instanceof CrashException ? ((CrashException) error).getReport() : new CrashReport("Unexpected error", error); // i18n-ignore: the game's own report title
		report = mc.addSystemDetailsToCrashReport(report);
		// The game's own place and name for it, so the launcher and the player find it as always.
		File file = new File(new File(mc.runDirectory, "crash-reports"), "crash-" + new SimpleDateFormat("yyyy-MM-dd_HH.mm.ss").format(new Date()) + "-client.txt");
		ArcticLegacy.LOG.error("The game loop crashed; keeping the game open\n" + report.asString());
		if (!report.writeToFile(file)) {
			throw new IOException("crash report not written: " + file);
		}
		return file.getName();
	}

	@Override
	public void quit() {
		MinecraftClient.getInstance().scheduleStop();
	}
}
