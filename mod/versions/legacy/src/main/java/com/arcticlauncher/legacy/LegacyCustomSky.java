// i18n-ignore-file: log lines and class names, nothing people read in the game.
package com.arcticlauncher.legacy;

import com.arcticlauncher.client.sky.CustomSky;
import com.arcticlauncher.client.sky.SkyBox;
import com.arcticlauncher.client.sky.SkyLayer;
import com.mojang.blaze3d.platform.GlStateManager;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import javax.imageio.ImageIO;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.TextureUtil;
import net.minecraft.entity.Entity;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * Custom Sky on 1.8.9-1.12.2: resource packs' OptiFine/MCPatcher sky layers, drawn where OptiFine draws them (over
 * the sky's colour and sunrise, under the sun, moon and stars; fog off, nothing written to the depth buffer; the End's over its own sky). What to
 * draw comes from the shared {@link CustomSky}; this only loads the pictures and draws the boxes.
 */
public final class LegacyCustomSky {
	/** OptiFine draws these skies itself (Forge 1.8.9 with OptiFine installed): leave them to it. */
	private static final boolean OPTIFINE = present("optifine.Config") || present("net.optifine.Config") || present("Config");
	private static final FloatBuffer MATRIX = BufferUtils.createFloatBuffer(16);
	private static final float[] PROJECTION = new float[16];
	/** The box as a display list (0: not made yet). */
	private static int box;
	private static boolean failed;

	private static final CustomSky.Host HOST = new CustomSky.Host() {
		@Override
		public InputStream open(String namespace, String path) throws IOException {
			try {
				return MinecraftClient.getInstance().getResourceManager().getResource(new Identifier(namespace, path)).getInputStream();
			} catch (java.io.FileNotFoundException e) {
				return null;
			}
		}

		@Override
		public Object loadTexture(String namespace, String path) {
			try {
				BufferedImage image;
				InputStream in = open(namespace, path);
				if (in == null) {
					return null;
				}
				try {
					image = ImageIO.read(in);
				} finally {
					in.close();
				}
				if (image == null || image.getWidth() <= 0 || image.getHeight() <= 0) {
					return null;
				}
				int max = GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE);
				if (image.getWidth() > max || image.getHeight() > max) {
					warn("Custom sky: " + path + " is " + image.getWidth() + "x" + image.getHeight() + ", larger than this graphics card takes (" + max + ")");
					return null;
				}
				// As OptiFine loads them: sharp pixels, no mipmaps.
				return Integer.valueOf(TextureUtil.method_5860(GL11.glGenTextures(), image, false, false));
			} catch (IOException e) {
				warn("Custom sky: " + path + " could not be read: " + e);
				return null;
			} catch (RuntimeException e) {
				warn("Custom sky: " + path + " could not be loaded: " + e);
				return null;
			} catch (OutOfMemoryError e) {
				warn("Custom sky: " + path + " is too large to load");
				return null;
			}
		}

		@Override
		public int maxTextureSize() {
			return GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE);
		}

		@Override
		public void freeTexture(Object texture) {
			GlStateManager.deleteTexture(((Integer) texture).intValue());
		}

		/** The biome's registry id from 1.9 on ("minecraft:ice_flats", a mod's with its namespace); 1.8.9 has only names. */
		@Override
		public String biome() {
			//#if MC >= 1.9
			net.minecraft.world.biome.Biome biome = cameraBiome();
			Identifier id = biome == null ? null : net.minecraft.world.biome.Biome.REGISTRY.getIdentifier(biome);
			return id == null ? biomeName() : id.toString();
			//#else
			return biomeName();
			//#endif
		}

		/** The name ("Ice Plains"): what OptiFine compares on these versions, so what their packs list. */
		@Override
		public String biomeName() {
			net.minecraft.world.biome.Biome biome = cameraBiome();
			if (biome == null) {
				return null;
			}
			//#if MC >= 1.9
			return biome.getName();
			//#else
			return biome.name;
			//#endif
		}

		private net.minecraft.world.biome.Biome cameraBiome() {
			MinecraftClient mc = MinecraftClient.getInstance();
			Entity camera = mc.getCameraEntity();
			return mc.world == null || camera == null ? null : mc.world.getBiome(new BlockPos(camera));
		}

		@Override
		public void warn(String message) {
			ArcticLegacy.LOG.warn(message);
		}
	};

	private LegacyCustomSky() {}

	private static boolean present(String name) {
		try {
			Class.forName(name, false, LegacyCustomSky.class.getClassLoader());
			return true;
		} catch (Throwable e) {
			return false;
		}
	}

	//#if DEV_SCENES
	/** For the self-test: the far plane by the game's sum, and as the last projection has it. */
	static String farPlanes() {
		return "game=" + MinecraftClient.getInstance().options.viewDistance * 32f + " matrix=" + com.arcticlauncher.client.sky.SkyMath.farPlane(PROJECTION);
	}
	//#endif

	/** Resource packs changed. */
	public static void reload() {
		CustomSky.invalidate();
	}

	/** The world folder of the world being drawn (0 overworld, -1 Nether, 1 End). */
	private static int worldId(World world) {
		//#if MC >= 1.9
		return world.dimension.getDimensionType().getId();
		//#else
		return world.dimension.getType();
		//#endif
	}

	/**
	 * Draws this frame's layers.
	 *
	 * @param inSky called from the middle of the overworld's sky (its state is set up); otherwise from a world whose
	 *     sky the game has finished or doesn't draw, and the state is set up and put back here
	 */
	public static void draw(float tickDelta, boolean inSky) {
		if (failed || OPTIFINE) {
			return;
		}
		MinecraftClient mc = MinecraftClient.getInstance();
		World world = mc.world;
		if (world == null) {
			return;
		}
		try {
			int id = worldId(world);
			// Worlds with an overworld-like sky are drawn from its middle; the End's layers come after its own sky.
			boolean end = id == CustomSky.END;
			if ((!inSky && !end) || CustomSky.idle(id)) {
				return;
			}
			Entity camera = mc.getCameraEntity();
			double y = camera == null ? 64.0 : camera.y + camera.getEyeHeight();
			SkyLayer[] layers = CustomSky.frame(HOST, id, world.getTimeOfDay(), world.getSkyAngle(tickDelta),
					world.getRainGradient(tickDelta), world.getThunderGradient(tickDelta), y);
			if (layers == null) {
				return;
			}
			if (box == 0) {
				box = compileBox();
			}
			// At a short render distance the sky is drawn no farther than 128 (4 chunks), and the box's corners are
			// 173 away: they would be cut off, leaving holes when looking at one. Drawn smaller, it fits. The far
			// plane is the game's own sum (the sky's projection is twice the render distance deep), and no farther
			// than the projection in use really has it.
			MATRIX.clear();
			GL11.glGetFloat(GL11.GL_PROJECTION_MATRIX, MATRIX);
			MATRIX.get(PROJECTION, 0, 16);
			float fit = SkyBox.fit(mc.options.viewDistance * 32f, PROJECTION);
			if (!inSky) {
				GlStateManager.disableFog();
				GlStateManager.depthMask(false);
			}
			GlStateManager.enableTexture();
			for (int i = 0; i < layers.length; i++) {
				SkyLayer l = layers[i];
				if (l.brightness <= 0f) {
					continue;
				}
				GlStateManager.bindTexture(((Integer) l.texture).intValue());
				if (l.blend.blend) {
					GlStateManager.disableAlphaTest();
					GlStateManager.enableBlend();
					// All four factors: the plain blendFunc leaves the state tracker's alpha factors stale.
					GlStateManager.blendFuncSeparate(l.blend.src, l.blend.dst, l.blend.src, l.blend.dst);
				} else {
					GlStateManager.enableAlphaTest();
					GlStateManager.disableBlend();
				}
				GlStateManager.color(l.red, l.green, l.blue, l.alpha);
				MATRIX.clear();
				MATRIX.put(l.model).flip();
				GL11.glPushMatrix();
				GL11.glMultMatrix(MATRIX);
				if (fit != 1f) {
					GL11.glScalef(fit, fit, fit);
				}
				GL11.glCallList(box);
				GL11.glPopMatrix();
			}
			// What the game expects next: the sun's blend in the overworld, a finished sky elsewhere.
			GlStateManager.color(1f, 1f, 1f, 1f);
			if (inSky) {
				GlStateManager.disableAlphaTest();
				GlStateManager.enableBlend();
				GlStateManager.blendFuncSeparate(770, 1, 1, 0);
			} else {
				GlStateManager.blendFuncSeparate(770, 771, 1, 0);
				GlStateManager.disableBlend();
				GlStateManager.enableAlphaTest();
				GlStateManager.depthMask(true);
			}
		} catch (RuntimeException e) {
			failed = true;
			ArcticLegacy.LOG.warn("Custom sky turned off: {}", e.toString());
		}
	}

	private static int compileBox() {
		int list = GL11.glGenLists(1);
		GL11.glNewList(list, GL11.GL_COMPILE);
		GL11.glBegin(GL11.GL_QUADS);
		for (int v = 0; v < SkyBox.VERTICES; v++) {
			GL11.glTexCoord2f(SkyBox.UVS[v * 2], SkyBox.UVS[v * 2 + 1]);
			GL11.glVertex3f(SkyBox.POSITIONS[v * 3], SkyBox.POSITIONS[v * 3 + 1], SkyBox.POSITIONS[v * 3 + 2]);
		}
		GL11.glEnd();
		GL11.glEndList();
		return list;
	}
}
