// i18n-ignore-file: pipeline names and log lines, nothing people read in the game.
package com.arcticlauncher.mod;

//#if MC >= 26.1
import com.arcticlauncher.client.sky.CustomSky;
import com.arcticlauncher.client.sky.SkyBlend;
import com.arcticlauncher.client.sky.SkyBox;
import com.arcticlauncher.client.sky.SkyLayer;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
//#if MC >= 26.3
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.GpuTextureView;
//#elif MC >= 26.2
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.platform.BlendFactor;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTextureView;
//#else
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.SourceFactor;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
//#endif
import java.io.IOException;
import java.io.InputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.world.level.Level;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * Custom Sky on 26.1 and later: resource packs' OptiFine/MCPatcher sky layers, drawn where OptiFine draws them
 * (over the sky's colour and the sunrise, under the sun, moon and stars). What to draw comes from the shared
 * {@link CustomSky}; the drawing goes through the game's own render passes (they may run on Vulkan), with one
 * pipeline per blend method built like the game's sun and moon pipeline.
 */
public final class CustomSkyGpu {

	// SkyRenderPipeline is the game's RenderPipeline class (the build puts each version's in: the plain name is taken
	// by a rule that turns it into the GUI's pipeline class on 26.4).
	private static final SkyRenderPipeline[] PIPELINES = new SkyRenderPipeline[SkyBlend.values().length];
	private static final Matrix4f MODEL = new Matrix4f();
	private static GpuBufferSlice[] slices = new GpuBufferSlice[8];
	private static GpuBuffer box;
	private static final PendingFrame FRAME = new PendingFrame();
	private static boolean warned;

	private static final CustomSky.Host HOST = new CustomSky.Host() {
		@Override
		public InputStream open(String namespace, String path) throws IOException {
			java.util.Optional<net.minecraft.server.packs.resources.Resource> resource =
					Minecraft.getInstance().getResourceManager().getResource(Compat.id(namespace, path));
			return resource.isPresent() ? resource.get().open() : null;
		}

		/**
		 * A texture of our own, never the texture manager's for the file: that one is shared with whoever else draws
		 * the file (a layer may name one of the game's own pictures, the End's sky for one), and letting go of it
		 * would close it under them. Sharp pixels, no mipmaps, as OptiFine loads them.
		 */
		@Override
		public Object loadTexture(String namespace, String path) {
			NativeImage image = null;
			try {
				InputStream in = open(namespace, path);
				if (in == null) {
					return null;
				}
				try {
					image = NativeImage.read(in);
				} finally {
					in.close();
				}
				if (image.getWidth() <= 0 || image.getHeight() <= 0) {
					return null;
				}
				String label = "Arctic custom sky " + namespace + ":" + path;
				return new DynamicTexture(() -> label, image);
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
				// The pixels are on the graphics card now (or never will be): the copy in memory isn't needed.
				if (image != null) {
					image.close();
				}
			}
		}

		/** The device's own limit (whichever backend it is), so a picture it can't take isn't even decoded. */
		@Override
		public int maxTextureSize() {
			try {
				//#if MC >= 26.2
				return RenderSystem.getDevice().getDeviceInfo().limits().maxTextureSize();
				//#else
				return RenderSystem.getDevice().getMaxTextureSize();
				//#endif
			} catch (RuntimeException e) {
				return 0;
			}
		}

		@Override
		public void freeTexture(Object texture) {
			// Invalidation may run between extraction and drawing. Drop the frame before its first picture closes.
			FRAME.clear();
			((DynamicTexture) texture).close();
		}

		@Override
		public String biome() {
			Minecraft mc = Minecraft.getInstance();
			return mc.level == null ? null : Compat.biomeFullId(mc.level, camera(mc).blockPosition());
		}

		@Override
		public void warn(String message) {
			ArcticMod.LOG.warn(message);
		}
	};

	private CustomSkyGpu() {}

	//#if DEV_SCENES
	/** For the self-test: the device's limit as the layers' pictures are checked against. */
	static int maxTextureSize() {
		return HOST.maxTextureSize();
	}
	//#endif

	private static net.minecraft.client.Camera camera(Minecraft mc) {
		//#if MC >= 26.2
		return mc.gameRenderer.mainCamera();
		//#else
		return mc.gameRenderer.getMainCamera();
		//#endif
	}

	/** The world folder for the world being drawn, or a number no pack uses (worlds mods add have no folder). */
	private static int worldId(Level level) {
		if (level.dimension() == Level.OVERWORLD) {
			return CustomSky.OVERWORLD;
		}
		if (level.dimension() == Level.END) {
			return CustomSky.END;
		}
		return level.dimension() == Level.NETHER ? CustomSky.NETHER : Integer.MAX_VALUE;
	}

	/**
	 * Before the frame is drawn (while the sky's state is gathered): works out this frame's layers and loads what they
	 * need. Pictures and buffers can't be uploaded once a render pass is open, and the sky is drawn inside one.
	 *
	 * @param sunAngle the sun's angle in radians
	 */
	public static void prepare(float partialTick, float sunAngle) {
		Minecraft mc = Minecraft.getInstance();
		try {
			FRAME.begin(CustomSky::invalidate);
			if (mc.level == null) {
				return;
			}
			int id = worldId(mc.level);
			if ((id != CustomSky.OVERWORLD && id != CustomSky.END) || CustomSky.idle(id) || ShaderPackState.inUse()) {
				return;
			}
			// The End has no day: the game doesn't even work its sun angle out (what the sky's state holds there is
			// whatever the last overworld frame left), and it is 0 on every version before.
			float celestial = id == CustomSky.END ? 0f : (float) (sunAngle / (Math.PI * 2.0));
			celestial -= (float) Math.floor(celestial);
			SkyLayer[] layers = CustomSky.frame(HOST, id, mc.level.getDefaultClockTime(), celestial, mc.level.getRainLevel(partialTick),
					mc.level.getThunderLevel(partialTick), camera(mc).position().y);
			if (layers != null && box == null) {
				box = buildBox();
			}
			FRAME.set(layers, id == CustomSky.END);
		} catch (RuntimeException e) {
			warnOnce(e);
		}
	}

	/** A draw may be inside a render pass. Defer replacing a lost texture until the next extraction. */
	static final class PendingFrame {
		private SkyLayer[] layers;
		private boolean end;
		private boolean reload;

		void begin(Runnable invalidate) {
			clear();
			if (reload) {
				reload = false;
				invalidate.run();
			}
		}

		void set(SkyLayer[] layers, boolean end) {
			this.layers = layers;
			this.end = end;
		}

		void clear() {
			layers = null;
		}

		void textureLost() {
			clear();
			reload = true;
		}

		SkyLayer[] take(boolean inSky) {
			if (inSky == end) {
				return null;
			}
			SkyLayer[] result = layers;
			clear();
			return result;
		}
	}

	private static void warnOnce(RuntimeException e) {
		if (!warned) {
			warned = true;
			ArcticMod.LOG.warn("Custom sky skipped a frame: {}", e.toString());
		}
	}

	/** Each visible layer's turn and colour written for the shaders (before a pass is opened, where we open it). */
	private static void transforms(SkyLayer[] layers) {
		if (slices.length < layers.length) {
			slices = new GpuBufferSlice[layers.length];
		}
		// At the shortest render distances the box's corners would be past the far plane (the camera's own sum).
		Minecraft mc = Minecraft.getInstance();
		float fit = SkyBox.fit(Math.max(mc.options.getEffectiveRenderDistance() * 64f, mc.options.cloudRange().get() * 16f));
		for (int i = 0; i < layers.length; i++) {
			SkyLayer l = layers[i];
			if (l.brightness <= 0f) {
				continue;
			}
			MODEL.set(l.model);
			// New objects, as the game's own sky makes: the uniform writer keeps what it is given to compare with the next.
			Matrix4f modelView = new Matrix4f(RenderSystem.getModelViewStack()).mul(MODEL).scale(fit);
			Vector4f color = new Vector4f(l.red, l.green, l.blue, l.alpha);
			//#if MC >= 26.2
			slices[i] = RenderSystem.getDynamicUniforms().writeTransform(modelView, color);
			//#else
			slices[i] = RenderSystem.getDynamicUniforms().writeTransform(modelView, color, new org.joml.Vector3f(), new Matrix4f());
			//#endif
		}
	}

	private static void drawLayers(RenderPass pass, SkyLayer[] layers) {
		//#if MC >= 26.2
		RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		//#else
		RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
		//#endif
		GpuBuffer indexBuffer = indices.getBuffer(36);
		for (int i = 0; i < layers.length; i++) {
			SkyLayer l = layers[i];
			if (l.brightness <= 0f) {
				continue;
			}
			DynamicTexture picture = (DynamicTexture) l.texture;
			// Older DynamicTextures throw after close. On 26.4 the view itself can be closed.
			GpuTextureView view;
			try {
				view = picture.getTextureView();
				if (view.isClosed() || view.texture().isClosed()) {
					FRAME.textureLost();
					return;
				}
			} catch (IllegalStateException closed) {
				FRAME.textureLost();
				return;
			}
			//#if MC >= 26.4
			pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline(l.blend), pass.activeSubpass()));
			//#elif MC >= 26.3
			pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline(l.blend)));
			//#else
			pass.setPipeline(pipeline(l.blend));
			//#endif
			RenderSystem.bindDefaultUniforms(pass);
			pass.setUniform("DynamicTransforms", slices[i]);
			//#if MC >= 26.3
			pass.setUniform("Sampler0", view, picture.getSampler());
			//#else
			pass.bindTexture("Sampler0", view, picture.getSampler());
			//#endif
			//#if MC >= 26.2
			pass.setVertexBuffer(0, box.slice());
			pass.setIndexBuffer(indexBuffer, indices.type());
			pass.drawIndexed(36, 1, 0, 0, 0);
			//#else
			pass.setVertexBuffer(0, box);
			pass.setIndexBuffer(indexBuffer, indices.type());
			pass.drawIndexed(0, 0, 36, 1);
			//#endif
		}
	}

	//#if MC >= 26.3
	/** Inside the game's own sky pass. */
	public static void draw(RenderPass pass, boolean inSky) {
		try {
			SkyLayer[] layers = FRAME.take(inSky);
			if (layers == null) {
				return;
			}
			transforms(layers);
			drawLayers(pass, layers);
		} catch (RuntimeException e) {
			warnOnce(e);
		}
	}
	//#else
	/** Between the game's sky passes (each of its sky parts is a pass of its own here): one pass for all layers. */
	public static void draw(com.mojang.blaze3d.pipeline.RenderTarget target, boolean inSky) {
		try {
			SkyLayer[] layers = FRAME.take(inSky);
			if (layers == null || target == null) {
				return;
			}
			transforms(layers);
			//#if MC >= 26.2
			try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Arctic custom sky",
					target.getColorTextureView(), java.util.Optional.empty(), target.getDepthTextureView(), java.util.OptionalDouble.empty())) {
			//#else
			try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Arctic custom sky",
					target.getColorTextureView(), java.util.OptionalInt.empty(), target.getDepthTextureView(), java.util.OptionalDouble.empty())) {
			//#endif
				drawLayers(pass, layers);
			}
		} catch (RuntimeException e) {
			warnOnce(e);
		}
	}
	//#endif

	private static GpuBuffer buildBox() {
		try (ByteBufferBuilder bytes = ByteBufferBuilder.exactlySized(SkyBox.VERTICES * DefaultVertexFormat.POSITION_TEX.getVertexSize())) {
			//#if MC >= 26.2
			BufferBuilder builder = new BufferBuilder(bytes, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_TEX);
			//#else
			BufferBuilder builder = new BufferBuilder(bytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
			//#endif
			for (int v = 0; v < SkyBox.VERTICES; v++) {
				builder.addVertex(SkyBox.POSITIONS[v * 3], SkyBox.POSITIONS[v * 3 + 1], SkyBox.POSITIONS[v * 3 + 2])
						.setUv(SkyBox.UVS[v * 2], SkyBox.UVS[v * 2 + 1]);
			}
			try (MeshData mesh = builder.buildOrThrow()) {
				return RenderSystem.getDevice().createBuffer(() -> "Arctic custom sky box", GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer());
			}
		}
	}

	/** REPLACE tests the faded alpha. The game's shader only rejects transparent texels before modulation. */
	static net.minecraft.resources.Identifier fragmentShader(SkyBlend blend) {
		return blend == SkyBlend.REPLACE ? Compat.id("arctic", "core/custom_sky_replace") : Compat.id("minecraft", "core/position_tex");
	}

	//#if MC >= 26.4
	private static SkyRenderPipeline pipeline(SkyBlend blend) {
		SkyRenderPipeline made = PIPELINES[blend.ordinal()];
		if (made == null) {
			made = SkyRenderPipeline.builder(net.minecraft.client.renderer.pipeline.RenderPipelines.GLOBALS_SNIPPET)
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
					.withLocation(Compat.id("arctic", "pipeline/custom_sky_" + blend.name().toLowerCase(java.util.Locale.ROOT)))
					.withVertexShader("core/position_tex")
					.withFragmentShader(fragmentShader(blend))
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.SAMPLER0)
					.withColorTargetState(target(blend))
					.withCull(false)
					.withVertexBinding(0, DefaultVertexFormat.POSITION_TEX)
					.withPrimitiveTopology(PrimitiveTopology.QUADS)
					.build();
			PIPELINES[blend.ordinal()] = made;
		}
		return made;
	}
	//#elif MC >= 26.3
	private static SkyRenderPipeline pipeline(SkyBlend blend) {
		SkyRenderPipeline made = PIPELINES[blend.ordinal()];
		if (made == null) {
			made = SkyRenderPipeline.builder()
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.GLOBALS)
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
					.withLocation(Compat.id("arctic", "pipeline/custom_sky_" + blend.name().toLowerCase(java.util.Locale.ROOT)))
					.withVertexShader("core/position_tex")
					.withFragmentShader(fragmentShader(blend))
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.SAMPLER0)
					.withColorTargetState(target(blend))
					.withCull(false)
					.withVertexBinding(0, DefaultVertexFormat.POSITION_TEX)
					.withPrimitiveTopology(PrimitiveTopology.QUADS)
					.build();
			PIPELINES[blend.ordinal()] = made;
		}
		return made;
	}
	//#elif MC >= 26.2
	private static SkyRenderPipeline pipeline(SkyBlend blend) {
		SkyRenderPipeline made = PIPELINES[blend.ordinal()];
		if (made == null) {
			made = SkyRenderPipeline.builder()
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.GLOBALS)
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.MATRICES_PROJECTION)
					.withLocation(Compat.id("arctic", "pipeline/custom_sky_" + blend.name().toLowerCase(java.util.Locale.ROOT)))
					.withVertexShader("core/position_tex")
					.withFragmentShader(fragmentShader(blend))
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.SAMPLER0)
					.withColorTargetState(target(blend))
					.withCull(false)
					.withVertexBinding(0, DefaultVertexFormat.POSITION_TEX)
					.withPrimitiveTopology(PrimitiveTopology.QUADS)
					.build();
			PIPELINES[blend.ordinal()] = made;
		}
		return made;
	}
	//#else
	private static SkyRenderPipeline pipeline(SkyBlend blend) {
		SkyRenderPipeline made = PIPELINES[blend.ordinal()];
		if (made == null) {
			made = SkyRenderPipeline.builder()
					.withUniform("DynamicTransforms", com.mojang.blaze3d.shaders.UniformType.UNIFORM_BUFFER)
					.withUniform("Projection", com.mojang.blaze3d.shaders.UniformType.UNIFORM_BUFFER)
					.withLocation(Compat.id("arctic", "pipeline/custom_sky_" + blend.name().toLowerCase(java.util.Locale.ROOT)))
					.withVertexShader("core/position_tex")
					.withFragmentShader(fragmentShader(blend))
					.withSampler("Sampler0")
					.withColorTargetState(target(blend))
					.withCull(false)
					.withVertexFormat(DefaultVertexFormat.POSITION_TEX, VertexFormat.Mode.QUADS)
					.build();
			PIPELINES[blend.ordinal()] = made;
		}
		return made;
	}
	//#endif

	/** The blend as the game's pipelines say it. REPLACE has none: the layer's picture simply covers the sky. */
	private static ColorTargetState target(SkyBlend blend) {
		//#if MC >= 26.2
		switch (blend) {
			case ALPHA: return new ColorTargetState(new BlendFunction(BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA));
			case ADD: return new ColorTargetState(new BlendFunction(BlendFactor.SRC_ALPHA, BlendFactor.ONE));
			case SUBTRACT: return new ColorTargetState(new BlendFunction(BlendFactor.ONE_MINUS_DST_COLOR, BlendFactor.ZERO));
			case MULTIPLY: return new ColorTargetState(new BlendFunction(BlendFactor.DST_COLOR, BlendFactor.ONE_MINUS_SRC_ALPHA));
			case DODGE: return new ColorTargetState(new BlendFunction(BlendFactor.ONE, BlendFactor.ONE));
			case BURN: return new ColorTargetState(new BlendFunction(BlendFactor.ZERO, BlendFactor.ONE_MINUS_SRC_COLOR));
			case SCREEN: return new ColorTargetState(new BlendFunction(BlendFactor.ONE, BlendFactor.ONE_MINUS_SRC_COLOR));
			case OVERLAY: return new ColorTargetState(new BlendFunction(BlendFactor.DST_COLOR, BlendFactor.SRC_COLOR));
			default: return ColorTargetState.DEFAULT;
		}
		//#else
		switch (blend) {
			case ALPHA: return new ColorTargetState(new BlendFunction(SourceFactor.SRC_ALPHA, DestFactor.ONE_MINUS_SRC_ALPHA));
			case ADD: return new ColorTargetState(new BlendFunction(SourceFactor.SRC_ALPHA, DestFactor.ONE));
			case SUBTRACT: return new ColorTargetState(new BlendFunction(SourceFactor.ONE_MINUS_DST_COLOR, DestFactor.ZERO));
			case MULTIPLY: return new ColorTargetState(new BlendFunction(SourceFactor.DST_COLOR, DestFactor.ONE_MINUS_SRC_ALPHA));
			case DODGE: return new ColorTargetState(new BlendFunction(SourceFactor.ONE, DestFactor.ONE));
			case BURN: return new ColorTargetState(new BlendFunction(SourceFactor.ZERO, DestFactor.ONE_MINUS_SRC_COLOR));
			case SCREEN: return new ColorTargetState(new BlendFunction(SourceFactor.ONE, DestFactor.ONE_MINUS_SRC_COLOR));
			case OVERLAY: return new ColorTargetState(new BlendFunction(SourceFactor.DST_COLOR, DestFactor.SRC_COLOR));
			default: return ColorTargetState.DEFAULT;
		}
		//#endif
	}
}
//#endif
