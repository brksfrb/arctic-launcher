// i18n-ignore-file: shader code and log lines, nothing people read in the game.
package com.arcticlauncher.mod;

//#if MC < 26.1
import com.arcticlauncher.client.sky.CustomSky;
import com.arcticlauncher.client.sky.SkyBox;
import com.arcticlauncher.client.sky.SkyLayer;
import com.arcticlauncher.client.sky.SkyMath;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.Level;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryUtil;

/**
 * Custom Sky from 1.13 up to 1.21.11: resource packs' OptiFine/MCPatcher sky layers, drawn where OptiFine draws
 * them (over the sky's colour and the sunrise, under the sun, moon and stars; no fog, nothing written to depth).
 * What to draw comes from the shared {@link CustomSky}. The drawing is plain OpenGL on textures of its own, like
 * {@link MotionBlurGL}: the game's renderer changes with nearly every version, a textured box does not. Every bit
 * of GL state it touches is put back, so the game's state tracking stays right.
 */
public final class CustomSkyGL {
	private static final FloatBuffer FLOATS = BufferUtils.createFloatBuffer(16);
	private static final IntBuffer W = BufferUtils.createIntBuffer(1);
	private static final IntBuffer H = BufferUtils.createIntBuffer(1);
	private static final IntBuffer C = BufferUtils.createIntBuffer(1);
	/** The camera's turn and the projection the sky is drawn with (column-major). */
	private static final float[] VIEW = new float[16];
	private static final float[] PROJECTION = new float[16];
	private static final float[] VIEW_PROJECTION = new float[16];
	private static final float[] MVP = new float[16];
	private static boolean failed;
	/** OptiFine itself (through OptiFabric) draws these skies: leave them to it. */
	private static final boolean OPTIFINE = net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("optifabric");
	//#if MC >= 1.17
	private static int program;
	private static int mvpUniform;
	private static int colorUniform;
	private static int cutoutUniform;
	private static int vertexArray;
	private static int vertexBuffer;

	private static final class Samplers {
		static final boolean SUPPORTED = GL.getCapabilities().OpenGL33;
	}
	//#endif

	private static final CustomSky.Host HOST = new CustomSky.Host() {
		@Override
		public InputStream open(String namespace, String path) throws IOException {
			ResourceManager manager = Minecraft.getInstance().getResourceManager();
			Identifier id = Compat.id(namespace, path);
			//#if MC >= 1.19
			java.util.Optional<net.minecraft.server.packs.resources.Resource> resource = manager.getResource(id);
			return resource.isPresent() ? resource.get().open() : null;
			//#else
			try {
				return manager.getResource(id).getInputStream();
			} catch (java.io.FileNotFoundException e) {
				return null;
			}
			//#endif
		}

		@Override
		public Object loadTexture(String namespace, String path) {
			ByteBuffer file = null;
			ByteBuffer pixels = null;
			try {
				InputStream in = open(namespace, path);
				if (in == null) {
					return null;
				}
				byte[] bytes;
				try {
					ByteArrayOutputStream out = new ByteArrayOutputStream();
					byte[] chunk = new byte[65536];
					for (int n; (n = in.read(chunk)) > 0;) {
						out.write(chunk, 0, n);
					}
					bytes = out.toByteArray();
				} finally {
					in.close();
				}
				file = MemoryUtil.memAlloc(bytes.length);
				file.put(bytes).flip();
				pixels = STBImage.stbi_load_from_memory(file, W, H, C, 4);
				int width = W.get(0);
				int height = H.get(0);
				if (pixels == null || width <= 0 || height <= 0) {
					return null;
				}
				int max = GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE);
				if (width > max || height > max) {
					warn("Custom sky: " + path + " is " + width + "x" + height + ", larger than this graphics card takes (" + max + ")");
					return null;
				}
				return Integer.valueOf(upload(pixels, width, height));
			} catch (IOException e) {
				warn("Custom sky: " + path + " could not be read: " + e);
				return null;
			} catch (RuntimeException e) {
				warn("Custom sky: " + path + " could not be loaded: " + e);
				return null;
			} catch (OutOfMemoryError e) {
				warn("Custom sky: " + path + " is too large to load");
				return null;
			} finally {
				if (pixels != null) {
					STBImage.stbi_image_free(pixels);
				}
				if (file != null) {
					MemoryUtil.memFree(file);
				}
			}
		}

		@Override
		public int maxTextureSize() {
			return GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE);
		}

		@Override
		public void freeTexture(Object texture) {
			GL11.glDeleteTextures(((Integer) texture).intValue());
		}

		@Override
		public String biome() {
			Minecraft mc = Minecraft.getInstance();
			if (mc.level == null) {
				return null;
			}
			//#if MC >= 1.21.11
			return Compat.biomeFullId(mc.level, mc.gameRenderer.getMainCamera().blockPosition());
			//#elif MC >= 1.14
			return Compat.biomeFullId(mc.level, mc.gameRenderer.getMainCamera().getBlockPosition());
			//#else
			net.minecraft.world.entity.Entity view = mc.getCameraEntity();
			return view == null ? null : Compat.biomeFullId(mc.level, new net.minecraft.core.BlockPos(view.x, view.y + view.getEyeHeight(), view.z));
			//#endif
		}

		@Override
		public void warn(String message) {
			ArcticMod.LOG.warn(message);
		}
	};

	private CustomSkyGL() {}

	/** Resource packs changed. */
	public static void reload() {
		CustomSky.invalidate();
	}

	/** Sharp pixels, no mipmaps, as OptiFine loads them; the game's texture state is left as it was. */
	private static int upload(ByteBuffer rgba, int width, int height) {
		int active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
		GL13.glActiveTexture(GL13.GL_TEXTURE0);
		int bound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		// Pixel buffers are OpenGL 2.1; a bound one would be read instead of our pixels.
		boolean pixelBuffers = GL.getCapabilities().OpenGL21;
		int unpackBuffer = pixelBuffers ? GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING) : 0;
		int alignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
		int rowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
		int skipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
		int skipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
		int id = GL11.glGenTextures();
		try {
			if (pixelBuffers) {
				GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
			}
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
			GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, rgba);
		} finally {
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, alignment);
			GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, rowLength);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, skipRows);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, skipPixels);
			if (pixelBuffers) {
				GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, unpackBuffer);
			}
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, bound);
			GL13.glActiveTexture(active);
		}
		return id;
	}

	/** The world folder for the world being drawn, or a number no pack uses (worlds mods add have no folder). */
	private static int worldId(Level level) {
		//#if MC >= 1.16
		if (level.dimension() == Level.OVERWORLD) {
			return CustomSky.OVERWORLD;
		}
		if (level.dimension() == Level.END) {
			return CustomSky.END;
		}
		if (level.dimension() == Level.NETHER) {
			return CustomSky.NETHER;
		}
		return Integer.MAX_VALUE;
		//#else
		return level.getDimension().getType().getId();
		//#endif
	}

	//#if MC >= 1.19.3
	/** The camera's turn for the draw that follows (the sky's pose). */
	public static void view(org.joml.Matrix4f matrix) {
		matrix.get(VIEW);
	}

	public static void projection(org.joml.Matrix4fc matrix) {
		matrix.get(PROJECTION);
	}
	//#elif MC >= 1.15
	public static void view(com.mojang.math.Matrix4f matrix) {
		FLOATS.clear();
		matrix.store(FLOATS);
		FLOATS.get(VIEW, 0, 16);
		FLOATS.clear();
	}

	public static void projection(com.mojang.math.Matrix4f matrix) {
		FLOATS.clear();
		matrix.store(FLOATS);
		FLOATS.get(PROJECTION, 0, 16);
		FLOATS.clear();
	}
	//#endif

	/**
	 * Draws this frame's layers with the view and projection given before (1.13 and 1.14 keep them in OpenGL).
	 *
	 * @param inSky called from the middle of the overworld's sky; otherwise after the End's
	 */
	public static void draw(float partialTick, boolean inSky) {
		Minecraft mc = Minecraft.getInstance();
		if (failed || mc.level == null || VulkanCompat.ACTIVE || OPTIFINE) {
			return;
		}
		try {
			int id = worldId(mc.level);
			if ((inSky ? id == CustomSky.END : id != CustomSky.END) || CustomSky.idle(id) || ShaderPackState.inUse()) {
				return;
			}
			long time = Compat.dayTime(mc.level);
			//#if MC >= 1.21.11
			double y = mc.gameRenderer.getMainCamera().position().y;
			//#elif MC >= 1.14
			double y = mc.gameRenderer.getMainCamera().getPosition().y;
			//#else
			net.minecraft.world.entity.Entity view = mc.getCameraEntity();
			double y = view == null ? 64.0 : view.y + view.getEyeHeight();
			//#endif
			// The End has no day: its sun angle stays 0 (as the game has it, and so OptiFine's layers there).
			SkyLayer[] layers = CustomSky.frame(HOST, id, time, id == CustomSky.END ? 0f : SkyMath.celestial(time, 0f),
					mc.level.getRainLevel(partialTick), mc.level.getThunderLevel(partialTick), y);
			if (layers == null) {
				return;
			}
			render(layers);
		} catch (RuntimeException e) {
			failed = true;
			ArcticMod.LOG.warn("Custom sky turned off: {}", e.toString());
		}
	}

	/**
	 * The far plane the game draws the sky with, by its own sum over the render distance (not read back from the
	 * projection: view bobbing is multiplied into that one from 1.15 on).
	 */
	private static float skyFar() {
		net.minecraft.client.renderer.GameRenderer renderer = Minecraft.getInstance().gameRenderer;
		//#if MC >= 1.17
		return renderer.getDepthFar();
		//#elif MC >= 1.15
		// The world's own projection.
		return renderer.getRenderDistance() * 4f;
		//#else
		// The sky has a projection of its own here, twice the render distance deep.
		return renderer.getRenderDistance() * 2f;
		//#endif
	}

	//#if DEV_SCENES
	/** For the self-test: the far plane by the game's sum, as the last projection has it, and as two of its numbers alone would say. */
	static String farPlanes() {
		return "game=" + skyFar() + " matrix=" + SkyMath.farPlane(PROJECTION) + " bare=" + PROJECTION[14] / (PROJECTION[10] + 1f);
	}
	//#endif

	//#if MC >= 1.21.5
	/** A framebuffer of our own over the picture the game draws the world in. */
	private static int framebuffer;

	/**
	 * From 1.21.5 the game draws in passes and binds the window's own framebuffer after each one, so between two of
	 * them (where the layers go) nothing drawn would reach the frame: aims at the picture the sky's passes draw in.
	 * Only its colour: the layers neither test nor write depth.
	 *
	 * @return whether there is something to draw in
	 */
	private static boolean bindTarget() {
		com.mojang.blaze3d.pipeline.RenderTarget target = Minecraft.getInstance().getMainRenderTarget();
		Object color = target == null ? null : target.getColorTexture();
		if (!(color instanceof com.mojang.blaze3d.opengl.GlTexture)) {
			return false;
		}
		if (framebuffer == 0) {
			framebuffer = GL30.glGenFramebuffers();
		}
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
		// Every frame: the game makes a new picture when the window's size changes.
		GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D,
				((com.mojang.blaze3d.opengl.GlTexture) color).glId(), 0);
		return true;
	}
	//#endif

	//#if MC >= 1.17
	/** 1.17+ runs a core OpenGL context: a small shader of our own and the box in a vertex buffer. */
	private static void render(SkyLayer[] layers) {
		if (program == 0) {
			setup();
		}
		//#if MC >= 1.21.5
		int savedDrawFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
		int savedReadFramebuffer = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
		//#endif
		int savedProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		int savedVertexArray = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
		int savedActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
		GL13.glActiveTexture(GL13.GL_TEXTURE0);
		int savedTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		int savedSampler = Samplers.SUPPORTED ? GL11.glGetInteger(GL33.GL_SAMPLER_BINDING) : 0;
		boolean savedBlend = GL11.glIsEnabled(GL11.GL_BLEND);
		int srcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
		int dstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
		int srcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
		int dstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
		boolean savedDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		boolean savedCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
		boolean savedDepthMask = GL11.glGetInteger(GL11.GL_DEPTH_WRITEMASK) != 0;
		try {
			//#if MC >= 1.21.5
			if (!bindTarget()) {
				return;
			}
			//#endif
			SkyMath.multiply(PROJECTION, 0, VIEW, 0, VIEW_PROJECTION, 0);
			// At a short render distance the box's corners would be past the far plane.
			float fit = SkyBox.fit(skyFar(), PROJECTION);
			GL20.glUseProgram(program);
			GL30.glBindVertexArray(vertexArray);
			// The game may leave a sampler object on unit 0 (1.21.x does); it would override the texture's own filtering.
			if (Samplers.SUPPORTED) {
				GL33.glBindSampler(0, 0);
			}
			GL11.glDisable(GL11.GL_DEPTH_TEST);
			GL11.glDisable(GL11.GL_CULL_FACE);
			GL11.glDepthMask(false);
			for (int i = 0; i < layers.length; i++) {
				SkyLayer l = layers[i];
				if (l.brightness <= 0f) {
					continue;
				}
				SkyMath.multiply(VIEW_PROJECTION, 0, l.model, 0, MVP, 0);
				if (fit != 1f) {
					SkyMath.scale(MVP, fit);
				}
				FLOATS.clear();
				FLOATS.put(MVP).flip();
				GL20.glUniformMatrix4fv(mvpUniform, false, FLOATS);
				GL20.glUniform4f(colorUniform, l.red, l.green, l.blue, l.alpha);
				if (l.blend.blend) {
					GL11.glEnable(GL11.GL_BLEND);
					GL11.glBlendFunc(l.blend.src, l.blend.dst);
					GL20.glUniform1f(cutoutUniform, 0f);
				} else {
					GL11.glDisable(GL11.GL_BLEND);
					GL20.glUniform1f(cutoutUniform, 0.1f);
				}
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, ((Integer) l.texture).intValue());
				GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 36);
			}
		} finally {
			FLOATS.clear();
			GL20.glUseProgram(savedProgram);
			GL30.glBindVertexArray(savedVertexArray);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedTexture);
			if (Samplers.SUPPORTED) {
				GL33.glBindSampler(0, savedSampler);
			}
			GL13.glActiveTexture(savedActive);
			setEnabled(GL11.GL_BLEND, savedBlend);
			GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
			setEnabled(GL11.GL_DEPTH_TEST, savedDepthTest);
			setEnabled(GL11.GL_CULL_FACE, savedCull);
			GL11.glDepthMask(savedDepthMask);
			//#if MC >= 1.21.5
			GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, savedDrawFramebuffer);
			GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, savedReadFramebuffer);
			//#endif
		}
	}

	private static void setup() {
		int vs = shader(GL20.GL_VERTEX_SHADER, "#version 150\n"
				+ "in vec3 Position;\n"
				+ "in vec2 UV;\n"
				+ "uniform mat4 MVP;\n"
				+ "out vec2 uv;\n"
				+ "void main() {\n"
				+ "  uv = UV;\n"
				+ "  gl_Position = MVP * vec4(Position, 1.0);\n"
				+ "}\n");
		int fs = shader(GL20.GL_FRAGMENT_SHADER, "#version 150\n"
				+ "uniform sampler2D Sky;\n"
				+ "uniform vec4 Color;\n"
				+ "uniform float Cutout;\n"
				+ "in vec2 uv;\n"
				+ "out vec4 fragColor;\n"
				+ "void main() {\n"
				+ "  vec4 c = texture(Sky, uv) * Color;\n"
				+ "  if (c.a < Cutout) { discard; }\n"
				+ "  fragColor = c;\n"
				+ "}\n");
		int p = GL20.glCreateProgram();
		GL20.glAttachShader(p, vs);
		GL20.glAttachShader(p, fs);
		GL20.glBindAttribLocation(p, 0, "Position");
		GL20.glBindAttribLocation(p, 1, "UV");
		GL20.glLinkProgram(p);
		GL20.glDeleteShader(vs);
		GL20.glDeleteShader(fs);
		if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == 0) {
			throw new IllegalStateException("sky shader: " + GL20.glGetProgramInfoLog(p));
		}
		mvpUniform = GL20.glGetUniformLocation(p, "MVP");
		colorUniform = GL20.glGetUniformLocation(p, "Color");
		cutoutUniform = GL20.glGetUniformLocation(p, "Cutout");
		int savedProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		GL20.glUseProgram(p);
		GL20.glUniform1i(GL20.glGetUniformLocation(p, "Sky"), 0);
		GL20.glUseProgram(savedProgram);
		int savedVertexArray = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
		int savedBuffer = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
		vertexArray = GL30.glGenVertexArrays();
		vertexBuffer = GL15.glGenBuffers();
		GL30.glBindVertexArray(vertexArray);
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vertexBuffer);
		FloatBuffer box = BufferUtils.createFloatBuffer(SkyBox.TRIANGLES.length);
		box.put(SkyBox.TRIANGLES).flip();
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, box, GL15.GL_STATIC_DRAW);
		GL20.glEnableVertexAttribArray(0);
		GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 20, 0L);
		GL20.glEnableVertexAttribArray(1);
		GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 20, 12L);
		GL30.glBindVertexArray(savedVertexArray);
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, savedBuffer);
		program = p;
	}

	private static int shader(int type, String source) {
		int s = GL20.glCreateShader(type);
		GL20.glShaderSource(s, source);
		GL20.glCompileShader(s);
		if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == 0) {
			throw new IllegalStateException("sky shader: " + GL20.glGetShaderInfoLog(s));
		}
		return s;
	}
	//#else
	/** Before 1.17 the context is a compatibility one: the fixed pipeline, as the game's own sky uses. */
	private static void render(SkyLayer[] layers) {
		int savedActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
		GL13.glActiveTexture(GL13.GL_TEXTURE0);
		int savedTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		boolean savedTextures = GL11.glIsEnabled(GL11.GL_TEXTURE_2D);
		boolean savedAlphaTest = GL11.glIsEnabled(GL11.GL_ALPHA_TEST);
		boolean savedFog = GL11.glIsEnabled(GL11.GL_FOG);
		boolean savedBlend = GL11.glIsEnabled(GL11.GL_BLEND);
		int srcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
		int dstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
		int srcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
		int dstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
		boolean savedDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		boolean savedCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
		boolean savedDepthMask = GL11.glGetInteger(GL11.GL_DEPTH_WRITEMASK) != 0;
		int savedMode = GL11.glGetInteger(GL11.GL_MATRIX_MODE);
		FLOATS.clear();
		GL11.glGetFloatv(GL11.GL_CURRENT_COLOR, FLOATS);
		float r = FLOATS.get(0);
		float g = FLOATS.get(1);
		float b = FLOATS.get(2);
		float a = FLOATS.get(3);
		// At a short render distance the box's corners would be past the far plane (the projection is OpenGL's own here).
		FLOATS.clear();
		GL11.glGetFloatv(GL11.GL_PROJECTION_MATRIX, FLOATS);
		FLOATS.get(PROJECTION, 0, 16);
		float fit = SkyBox.fit(skyFar(), PROJECTION);
		GL11.glMatrixMode(GL11.GL_MODELVIEW);
		GL11.glPushMatrix();
		try {
			//#if MC >= 1.15
			// From 1.15 the camera's turn is in the sky's pose, not in OpenGL's matrix.
			FLOATS.clear();
			FLOATS.put(VIEW).flip();
			GL11.glMultMatrixf(FLOATS);
			//#endif
			GL11.glEnable(GL11.GL_TEXTURE_2D);
			GL11.glDisable(GL11.GL_FOG);
			GL11.glDisable(GL11.GL_DEPTH_TEST);
			GL11.glDisable(GL11.GL_CULL_FACE);
			GL11.glDepthMask(false);
			for (int i = 0; i < layers.length; i++) {
				SkyLayer l = layers[i];
				if (l.brightness <= 0f) {
					continue;
				}
				if (l.blend.blend) {
					GL11.glDisable(GL11.GL_ALPHA_TEST);
					GL11.glEnable(GL11.GL_BLEND);
					GL11.glBlendFunc(l.blend.src, l.blend.dst);
				} else {
					GL11.glEnable(GL11.GL_ALPHA_TEST);
					GL11.glDisable(GL11.GL_BLEND);
				}
				GL11.glColor4f(l.red, l.green, l.blue, l.alpha);
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, ((Integer) l.texture).intValue());
				GL11.glPushMatrix();
				FLOATS.clear();
				FLOATS.put(l.model).flip();
				GL11.glMultMatrixf(FLOATS);
				if (fit != 1f) {
					GL11.glScalef(fit, fit, fit);
				}
				GL11.glBegin(GL11.GL_QUADS);
				for (int v = 0; v < SkyBox.VERTICES; v++) {
					GL11.glTexCoord2f(SkyBox.UVS[v * 2], SkyBox.UVS[v * 2 + 1]);
					GL11.glVertex3f(SkyBox.POSITIONS[v * 3], SkyBox.POSITIONS[v * 3 + 1], SkyBox.POSITIONS[v * 3 + 2]);
				}
				GL11.glEnd();
				GL11.glPopMatrix();
			}
		} finally {
			FLOATS.clear();
			GL11.glPopMatrix();
			GL11.glMatrixMode(savedMode);
			GL11.glColor4f(r, g, b, a);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedTexture);
			// Unit 0's own switch, so before the game's unit is made the active one again.
			setEnabled(GL11.GL_TEXTURE_2D, savedTextures);
			GL13.glActiveTexture(savedActive);
			setEnabled(GL11.GL_ALPHA_TEST, savedAlphaTest);
			setEnabled(GL11.GL_FOG, savedFog);
			setEnabled(GL11.GL_BLEND, savedBlend);
			GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
			setEnabled(GL11.GL_DEPTH_TEST, savedDepthTest);
			setEnabled(GL11.GL_CULL_FACE, savedCull);
			GL11.glDepthMask(savedDepthMask);
		}
	}
	//#endif

	private static void setEnabled(int cap, boolean on) {
		if (on) {
			GL11.glEnable(cap);
		} else {
			GL11.glDisable(cap);
		}
	}
}
//#endif
