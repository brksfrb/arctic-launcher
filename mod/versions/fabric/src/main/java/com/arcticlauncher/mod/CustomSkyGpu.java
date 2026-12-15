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
//#elif MC >= 26.2
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.platform.BlendFactor;
import com.mojang.blaze3d.systems.RenderPass;
//#else
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.SourceFactor;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.vertex.VertexFormat;
//#endif
import java.io.IOException;
import java.io.InputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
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
	/** A loaded picture: the game's texture for a pack file. */
	private static final class Picture {
		final Identifier id;
		final net.minecraft.client.renderer.texture.AbstractTexture texture;

		Picture(Identifier id, net.minecraft.client.renderer.texture.AbstractTexture texture) {
			this.id = id;
			this.texture = texture;
		}
	}

	// SkyRenderPipeline is the game's RenderPipeline class (the build puts each version's in: the plain name is taken
	// by a rule that turns it into the GUI's pipeline class on 26.4).
	private static final SkyRenderPipeline[] PIPELINES = new SkyRenderPipeline[SkyBlend.values().length];
	private static final Matrix4f MODEL = new Matrix4f();
	private static GpuBufferSlice[] slices = new GpuBufferSlice[8];
	private static GpuBuffer box;
	private static boolean failed;
	/** What prepare() worked out for the frame being drawn, and whether it is the End's. */
	private static SkyLayer[] pending;
	private static boolean pendingEnd;

	private static final CustomSky.Host HOST = new CustomSky.Host() {
		@Override
		public InputStream open(String namespace, String path) throws IOException {
			java.util.Optional<net.minecraft.server.packs.resources.Resource> resource =
					Minecraft.getInstance().getResourceManager().getResource(Compat.id(namespace, path));
			return resource.isPresent() ? resource.get().open() : null;
		}

		@Override
		public Object loadTexture(String namespace, String path) {
			try {
				// Read it once here: the texture manager would quietly hand out its "missing" picture for a broken file.
				InputStream in = open(namespace, path);
				if (in == null) {
					return null;
				}
				try (NativeImage image = NativeImage.read(in)) {
					if (image.getWidth() <= 0 || image.getHeight() <= 0) {
						return null;
					}
				} finally {
					in.close();
				}
				Identifier id = Compat.id(namespace, path);
				return new Picture(id, Minecraft.getInstance().getTextureManager().getTexture(id));
			} catch (IOException e) {
				warn("Custom sky: " + path + " could not be read: " + e);
				return null;
			} catch (RuntimeException e) {
				warn("Custom sky: " + path + " could not be loaded: " + e);
				return null;
			}
		}

		@Override
		public void freeTexture(Object texture) {
			Minecraft.getInstance().getTextureManager().release(((Picture) texture).id);
		}

		@Override
		public String biome() {
			Minecraft mc = Minecraft.getInstance();
			return mc.level == null ? null : Compat.biomeId(mc.level, camera(mc).blockPosition());
		}

		@Override
		public void warn(String message) {
			ArcticMod.LOG.warn(message);
		}
	};

	private CustomSkyGpu() {}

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
		pending = null;
		Minecraft mc = Minecraft.getInstance();
		if (failed || mc.level == null) {
			return;
		}
		try {
			int id = worldId(mc.level);
			if ((id != CustomSky.OVERWORLD && id != CustomSky.END) || CustomSky.idle(id) || ShaderPackState.inUse()) {
				return;
			}
			float celestial = (float) (sunAngle / (Math.PI * 2.0));
			celestial -= (float) Math.floor(celestial);
			SkyLayer[] layers = CustomSky.frame(HOST, id, mc.level.getDefaultClockTime(), celestial, mc.level.getRainLevel(partialTick),
					mc.level.getThunderLevel(partialTick), camera(mc).position().y);
			if (layers != null && box == null) {
				box = buildBox();
			}
			pending = layers;
			pendingEnd = id == CustomSky.END;
		} catch (RuntimeException e) {
			failed = true;
			ArcticMod.LOG.warn("Custom sky turned off: {}", e.toString());
		}
	}

	/**
	 * The layers {@link #prepare} left for this frame, once.
	 *
	 * @param inSky asked from the middle of the overworld's sky; otherwise after the End's
	 */
	private static SkyLayer[] take(boolean inSky) {
		SkyLayer[] layers = pending;
		if (layers == null || failed || inSky == pendingEnd) {
			return null;
		}
		pending = null;
		return layers;
	}

	/** Each visible layer's turn and colour written for the shaders (before a pass is opened, where we open it). */
	private static void transforms(SkyLayer[] layers) {
		if (slices.length < layers.length) {
			slices = new GpuBufferSlice[layers.length];
		}
		for (int i = 0; i < layers.length; i++) {
			SkyLayer l = layers[i];
			if (l.brightness <= 0f) {
				continue;
			}
			MODEL.set(l.model);
			// New objects, as the game's own sky makes: the uniform writer keeps what it is given to compare with the next.
			Matrix4f modelView = new Matrix4f(RenderSystem.getModelViewStack()).mul(MODEL);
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
			Picture picture = (Picture) l.texture;
			//#if MC >= 26.4
			pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline(l.blend), pass.activeSubpass()));
			//#elif MC >= 26.3
			pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline(l.blend)));
			//#else
			pass.setPipeline(pipeline(l.blend));
			//#endif
			RenderSystem.bindDefaultUniforms(pass);
			pass.setUniform("DynamicTransforms", slices[i]);
			//#if MC >= 26.4
			pass.setUniform("Sampler0", picture.texture.textureView(), picture.texture.sampler());
			//#elif MC >= 26.3
			pass.setUniform("Sampler0", picture.texture.getTextureView(), picture.texture.getSampler());
			//#else
			pass.bindTexture("Sampler0", picture.texture.getTextureView(), picture.texture.getSampler());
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
			SkyLayer[] layers = take(inSky);
			if (layers == null) {
				return;
			}
			transforms(layers);
			drawLayers(pass, layers);
		} catch (RuntimeException e) {
			failed = true;
			ArcticMod.LOG.warn("Custom sky turned off: {}", e.toString());
		}
	}
	//#else
	/** Between the game's sky passes (each of its sky parts is a pass of its own here): one pass for all layers. */
	public static void draw(com.mojang.blaze3d.pipeline.RenderTarget target, boolean inSky) {
		try {
			SkyLayer[] layers = take(inSky);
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
			failed = true;
			ArcticMod.LOG.warn("Custom sky turned off: {}", e.toString());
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

	//#if MC >= 26.4
	private static SkyRenderPipeline pipeline(SkyBlend blend) {
		SkyRenderPipeline made = PIPELINES[blend.ordinal()];
		if (made == null) {
			made = SkyRenderPipeline.builder(net.minecraft.client.renderer.pipeline.RenderPipelines.GLOBALS_SNIPPET)
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.PROJECTION)
					.withBindGroupLayout(net.minecraft.client.renderer.BindGroupLayouts.DYNAMIC_TRANSFORMS)
					.withLocation(Compat.id("arctic", "pipeline/custom_sky_" + blend.name().toLowerCase(java.util.Locale.ROOT)))
					.withVertexShader("core/position_tex")
					.withFragmentShader("core/position_tex")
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
					.withFragmentShader("core/position_tex")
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
					.withFragmentShader("core/position_tex")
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
					.withFragmentShader("core/position_tex")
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
