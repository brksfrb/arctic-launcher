package com.arcticlauncher.mod;

import com.arcticlauncher.client.CrashRecovery;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import net.minecraft.CrashReport;
//#if MC >= 1.21
import net.minecraft.ReportType;
//#endif
import net.minecraft.ReportedException;
import net.minecraft.client.Minecraft;

/** The game's side of {@link CrashRecovery}: the crash report the game itself would have written. */
public final class FabricCrashRecovery implements CrashRecovery.Game {
	private static final FabricCrashRecovery INSTANCE = new FabricCrashRecovery();

	private FabricCrashRecovery() {}

	public static boolean recover(Throwable error) {
		return CrashRecovery.recover(error, INSTANCE);
	}

	@Override
	public String writeReport(Throwable error) throws IOException {
		Minecraft mc = Minecraft.getInstance();
		CrashReport report = error instanceof ReportedException ? ((ReportedException) error).getReport() : new CrashReport("Unexpected error", error); // i18n-ignore: the game's own report title
		mc.fillReport(report);
		// The game's own place and name for it, so the launcher and the player find it as always.
		Path file = mc.gameDirectory.toPath().resolve("crash-reports")
				.resolve("crash-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss")) + "-client.txt");
		//#if MC >= 1.21
		ArcticMod.LOG.error("The game loop crashed; keeping the game open\n" + report.getFriendlyReport(ReportType.CRASH));
		boolean saved = report.saveToFile(file, ReportType.CRASH);
		//#else
		ArcticMod.LOG.error("The game loop crashed; keeping the game open\n" + report.getFriendlyReport());
		boolean saved = report.saveToFile(file.toFile());
		//#endif
		if (!saved) {
			throw new IOException("crash report not written: " + file);
		}
		return file.getFileName().toString();
	}

	@Override
	public void finishFrame() {
		//#if MC >= 26.2
		final Minecraft mc = Minecraft.getInstance();
		if (!mc.windowSurface().isAcquired()) {
			return;
		}
		// The end of the game's own renderFrame, which the crash never reached.
		CrashRecovery.release(new CrashRecovery.Surface() {
			@Override
			public boolean acquired() {
				return mc.windowSurface().isAcquired();
			}

			@Override
			public void blit() {
				mc.windowSurface().blitFromTexture(com.mojang.blaze3d.systems.RenderSystem.getDevice().createCommandEncoder(),
						mc.gameRenderer.mainRenderTarget().getColorTextureView());
			}

			@Override
			public void submit() {
				com.mojang.blaze3d.systems.RenderSystem.getDevice().createCommandEncoder().submit();
			}

			@Override
			public void present() {
				mc.windowSurface().present();
			}
		});
		com.mojang.blaze3d.systems.RenderSystem.getDynamicUniforms().reset();
		mc.levelRenderer.endFrame();
		//#endif
	}

	@Override
	public void leaveWorld() {
		FabricPlatform.leaveWorldAfterCrash();
	}

	@Override
	public void quit() {
		Minecraft.getInstance().stop();
	}
}
