package com.arcticlauncher.legacy;

import com.arcticlauncher.client.feature.PanoramaCapture;
import com.arcticlauncher.client.feature.TitlePanorama;
import com.arcticlauncher.client.gfx.RenderWork;
import java.io.File;
import java.io.InputStream;
import javax.imageio.ImageIO;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.Identifier;

/**
 * Arctic panorama faces as the title screen's panorama textures, 1.8.9-1.12.2 (Fabric and Forge; see core
 * {@link TitlePanorama}). Decoded off the render thread, uploaded between frames; the title screen's
 * {@code renderPanorama} binds them instead of vanilla's while {@link TitlePanorama#showing()}.
 */
public final class LegacyTitlePanorama implements TitlePanorama.Textures {
	public static final LegacyTitlePanorama INSTANCE = new LegacyTitlePanorama();

	private volatile int loaded;
	private volatile int loading;
	private volatile int failed;
	private Identifier[] ids;

	private LegacyTitlePanorama() {}

	@Override
	public boolean ready(File folder, int generation) {
		if (loaded == generation) {
			return true;
		}
		if (loading != generation && failed != generation) {
			loading = generation;
			decode(folder, generation);
		}
		return false;
	}

	@Override
	public boolean failed(int generation) {
		return failed == generation;
	}

	/** Vanilla's face id → the chosen panorama's, while it shows; anything else unchanged. */
	public static Identifier remap(Identifier id) {
		int index = id == null ? -1 : TitlePanorama.vanillaFace(id.getNamespace(), id.getPath());
		if (index < 0 || !TitlePanorama.showing()) {
			return id;
		}
		Identifier[] now = INSTANCE.ids;
		return now == null ? id : now[index];
	}

	private void decode(final File folder, final int generation) {
		Thread t = new Thread(() -> {
			try {
				final LegacyTextures.Pixels[] faces = new LegacyTextures.Pixels[PanoramaCapture.FACES];
				for (int i = 0; i < faces.length; i++) {
					try (InputStream in = TitlePanorama.openFace(folder, i)) {
						faces[i] = LegacyTextures.pixels(ImageIO.read(in));
					}
					if (faces[i] == null) {
						throw new java.io.IOException("can't read face " + i); // i18n-ignore
					}
				}
				RenderWork.post(() -> upload(faces, generation));
			} catch (Exception | OutOfMemoryError e) {
				RenderWork.post(() -> {
					if (generation == TitlePanorama.generation()) {
						failed = generation;
					}
				});
				ArcticLegacy.LOG.warn("title panorama {}: {}", folder, e.toString());
			}
		}, "arctic-title-panorama");
		t.setDaemon(true);
		t.start();
	}

	private void upload(LegacyTextures.Pixels[] faces, int generation) {
		if (generation != TitlePanorama.generation()) {
			return;
		}
		Identifier[] old = ids;
		ids = null;
		if (old != null) {
			for (Identifier id : old) {
				try {
					MinecraftClient.getInstance().getTextureManager().close(id);
				} catch (Exception ignored) {
					// Already dropped by a resource reload.
				}
			}
		}
		Identifier[] made = new Identifier[faces.length];
		for (int i = 0; i < faces.length; i++) {
			made[i] = new Identifier("arctic", TitlePanorama.texturePath(generation, i));
			if (!LegacyTextures.register(made[i], faces[i])) {
				for (int j = 0; j < i; j++) {
					MinecraftClient.getInstance().getTextureManager().close(made[j]);
				}
				failed = generation;
				return;
			}
		}
		ids = made;
		loaded = generation;
	}
}
