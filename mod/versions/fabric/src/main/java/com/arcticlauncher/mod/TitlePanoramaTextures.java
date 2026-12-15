package com.arcticlauncher.mod;

import com.arcticlauncher.client.feature.PanoramaCapture;
import com.arcticlauncher.client.feature.TitlePanorama;
import com.arcticlauncher.client.gfx.RenderWork;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.resources.Identifier;

/**
 * Arctic panorama faces as the title cube map's textures (see core {@link TitlePanorama}). The PNGs are
 * decoded off the render thread and uploaded between frames ({@link RenderWork}); {@code CubeMapMixin} swaps
 * them in for vanilla's while {@link TitlePanorama#showing()}. Up to 1.21.5 the cube map binds one texture per
 * face; from 1.21.6 it binds one cube texture, made here the way vanilla's {@code CubeMapTexture} makes its own.
 */
public final class TitlePanoramaTextures implements TitlePanorama.Textures {
	public static final TitlePanoramaTextures INSTANCE = new TitlePanoramaTextures();

	/** The generation whose textures are up (0 = none), the one being decoded, and one that failed. */
	private volatile int loaded;
	private volatile int loading;
	private volatile int failed;
	/** The uploaded textures' ids: six faces, or the one cube (1.21.6+). */
	private Identifier[] ids;

	private TitlePanoramaTextures() {}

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

	/** Vanilla's face (or cube) id → the chosen panorama's, while it shows; anything else unchanged. */
	public static Identifier remap(Identifier id) {
		if (id == null) {
			return null;
		}
		String namespace = id.getNamespace();
		String path = id.getPath();
		//#if MC >= 1.21.6
		boolean ours = TitlePanorama.isVanillaCube(namespace, path);
		int index = 0;
		//#else
		int index = TitlePanorama.vanillaFace(namespace, path);
		boolean ours = index >= 0;
		//#endif
		if (!ours || !(Compat.screen() instanceof TitleScreen) || !TitlePanorama.showing()) {
			return id;
		}
		Identifier[] now = INSTANCE.ids;
		return now == null || index >= now.length ? id : now[index];
	}

	private void decode(final File folder, final int generation) {
		Thread t = new Thread(() -> {
			try {
				//#if MC >= 1.21.6
				final NativeImage image = stack(folder);
				RenderWork.post(() -> uploadCube(folder, image, generation));
				//#else
				final NativeImage[] faces = readFaces(folder);
				RenderWork.post(() -> uploadFaces(faces, generation));
				//#endif
			} catch (Exception | OutOfMemoryError e) {
				RenderWork.post(() -> {
					if (generation == TitlePanorama.generation()) {
						failed = generation;
					}
				});
				ArcticMod.LOG.warn("title panorama {}: {}", folder, e.toString());
			}
		}, "arctic-title-panorama");
		t.setDaemon(true);
		t.start();
	}

	private static NativeImage read(File folder, int face) throws IOException {
		try (InputStream in = TitlePanorama.openFace(folder, face)) {
			return NativeImage.read(in);
		}
	}

	/** Drops the textures of an older choice (render thread). */
	private void releaseOld() {
		Identifier[] old = ids;
		ids = null;
		if (old != null) {
			for (Identifier id : old) {
				Minecraft.getInstance().getTextureManager().release(id);
			}
		}
	}

	//#if MC < 1.21.6
	private static NativeImage[] readFaces(File folder) throws IOException {
		NativeImage[] faces = new NativeImage[PanoramaCapture.FACES];
		try {
			for (int i = 0; i < faces.length; i++) {
				faces[i] = read(folder, i);
			}
			return faces;
		} catch (IOException | RuntimeException | OutOfMemoryError e) {
			for (NativeImage image : faces) {
				if (image != null) {
					image.close();
				}
			}
			throw e;
		}
	}

	private void uploadFaces(NativeImage[] faces, int generation) {
		if (generation != TitlePanorama.generation()) {
			for (NativeImage image : faces) {
				image.close();
			}
			return;
		}
		releaseOld();
		Identifier[] made = new Identifier[faces.length];
		for (int i = 0; i < faces.length; i++) {
			made[i] = Compat.id(ArcticMod.ID, TitlePanorama.texturePath(generation, i));
			try {
				Minecraft.getInstance().getTextureManager().register(made[i], Compat.texture("Arctic title panorama " + i, faces[i])); // i18n-ignore: a debug label
			} catch (RuntimeException e) {
				for (int j = 0; j < i; j++) {
					Minecraft.getInstance().getTextureManager().release(made[j]);
				}
				for (int j = i; j < faces.length; j++) {
					NativeImage image = faces[j];
					image.close();
				}
				failed = generation;
				ArcticMod.LOG.warn("title panorama face {}: {}", i, e.toString());
				return;
			}
		}
		ids = made;
		loaded = generation;
	}
	//#else
	/**
	 * Which face goes in each slot of the stacked image: the GPU's cube layer order (+X, -X, +Y, -Y, +Z, -Z), as
	 * vanilla's {@code CubeMapTexture.SUFFIXES} ({@code _1, _3, _5, _4, _0, _2}).
	 */
	private static final int[] LAYERS = {1, 3, 5, 4, 0, 2};

	/** The six faces stacked top to bottom in {@link #LAYERS} order, as vanilla's {@code CubeMapTexture.loadContents} does. */
	static NativeImage stack(File folder) throws IOException {
		NativeImage out = null;
		int w = 0;
		int h = 0;
		try {
			for (int i = 0; i < LAYERS.length; i++) {
				try (NativeImage face = read(folder, LAYERS[i])) {
					if (out == null) {
						w = face.getWidth();
						h = face.getHeight();
						out = new NativeImage(w, h * PanoramaCapture.FACES, false);
					} else if (face.getWidth() != w || face.getHeight() != h) {
						throw new IOException("face " + LAYERS[i] + " is " + face.getWidth() + "x" + face.getHeight() + ", not " + w + "x" + h); // i18n-ignore
					}
					// Flipped upside down, as vanilla does (the GPU cube texture counts rows from the bottom).
					face.copyRect(out, 0, 0, 0, i * h, w, h, false, true);
				}
			}
			return out;
		} catch (IOException | RuntimeException | OutOfMemoryError e) {
			if (out != null) {
				out.close();
			}
			throw e;
		}
	}

	private void uploadCube(File folder, NativeImage image, int generation) {
		if (generation != TitlePanorama.generation()) {
			image.close();
			return;
		}
		releaseOld();
		Identifier id = Compat.id(ArcticMod.ID, TitlePanorama.texturePath(generation, -1));
		//#if MC >= 26.4
		var manager = Minecraft.getInstance().getTextureManager();
		try {
			manager.registerProvider(id, new Cube(folder, image));
			manager.getTexture(id); // Consume the decoded image now, before a resource reload.
		} catch (RuntimeException e) {
			manager.release(id);
		//#else
		Cube cube = new Cube(id, folder);
		try {
			cube.apply(Cube.contents(image));
			Minecraft.getInstance().getTextureManager().register(id, cube);
		} catch (RuntimeException e) {
			cube.close();
		//#endif
			failed = generation;
			ArcticMod.LOG.warn("title panorama: {}", e.toString());
			return;
		}
		ids = new Identifier[] {id};
		loaded = generation;
	}

	/** The cube texture: on a resource reload it reads the faces from the source again. */
	//#if MC >= 26.4
	static final class Cube extends net.minecraft.client.renderer.texture.CubemapTextureProvider {
		private final File folder;
		private NativeImage first;

		Cube(File folder, NativeImage first) {
			this.folder = folder;
			this.first = first;
		}

		@Override
		public net.minecraft.client.renderer.texture.TextureContents prepareState(
				net.minecraft.server.packs.resources.ResourceManager resources, Identifier id) throws IOException {
			NativeImage image = first;
			first = null;
			return contents(image != null ? image : stack(folder));
		}
	//#else
	static final class Cube extends net.minecraft.client.renderer.texture.CubeMapTexture {
		private final File folder;

		Cube(Identifier id, File folder) {
			super(id);
			this.folder = folder;
		}

		@Override
		public net.minecraft.client.renderer.texture.TextureContents loadContents(net.minecraft.server.packs.resources.ResourceManager resources)
				throws IOException {
			return contents(stack(folder));
		}
	//#endif

		/** Vanilla's cube map metadata: blurred (linear), not clamped. */
		static net.minecraft.client.renderer.texture.TextureContents contents(NativeImage image) {
			//#if MC >= 1.21.11
			net.minecraft.client.resources.metadata.texture.TextureMetadataSection meta =
					new net.minecraft.client.resources.metadata.texture.TextureMetadataSection(true, false,
							net.minecraft.client.renderer.texture.MipmapStrategy.MEAN, 0.0F);
			//#else
			net.minecraft.client.resources.metadata.texture.TextureMetadataSection meta =
					new net.minecraft.client.resources.metadata.texture.TextureMetadataSection(true, false);
			//#endif
			return new net.minecraft.client.renderer.texture.TextureContents(image, meta);
		}
	}
	//#endif
}
