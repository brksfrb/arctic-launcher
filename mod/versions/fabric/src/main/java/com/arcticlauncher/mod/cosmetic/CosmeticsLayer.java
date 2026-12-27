package com.arcticlauncher.mod.cosmetic;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.looks.Attach;
import com.arcticlauncher.client.looks.Cosmetics;
import com.arcticlauncher.client.looks.CuboidModel;
import com.arcticlauncher.mod.Compat;
import com.arcticlauncher.client.looks.Look;
import com.arcticlauncher.client.looks.Xform;
import com.mojang.blaze3d.vertex.PoseStack;
//#if MC >= 1.15
import com.mojang.blaze3d.vertex.VertexConsumer;
//#endif
import net.minecraft.client.model.geom.ModelPart;
//#if MC >= 1.21.11
import net.minecraft.client.model.player.PlayerModel;
//#else
import net.minecraft.client.model.PlayerModel;
//#endif
//#if MC >= 1.14
import net.minecraft.client.renderer.entity.RenderLayerParent;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
//#else
import net.minecraft.client.render.entity.feature.FeatureRenderer;
import net.minecraft.client.renderer.entity.player.PlayerRenderer;
//#endif
import net.minecraft.resources.Identifier;
//#if MC >= 1.21.9
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
//#elif MC >= 1.15
import net.minecraft.client.renderer.MultiBufferSource;
//#endif
//#if MC >= 1.21.11
import net.minecraft.client.renderer.rendertype.RenderTypes;
//#elif MC >= 1.15
import net.minecraft.client.renderer.RenderType;
//#endif
//#if MC >= 1.21.2 && MC < 1.21.9
import net.minecraft.client.renderer.entity.state.PlayerRenderState;
//#endif
//#if MC < 1.21.2
import net.minecraft.client.player.AbstractClientPlayer;
//#endif

/**
 * Draws the Arctic cosmetics a player wears, attached to their model's parts.
 * Three shapes of layer across versions (entity-based up to 1.21.1,
 * state-based with buffers up to 1.21.8, state-based with a submit collector
 * after); the drawing itself is the same.
 */
//#if MC >= 1.21.9
public final class CosmeticsLayer extends RenderLayer<AvatarRenderState, PlayerModel>
		implements java.util.function.Predicate<AvatarRenderState> {
	public CosmeticsLayer(RenderLayerParent<AvatarRenderState, PlayerModel> parent) {
		super(parent);
	}

	/** The player a render state is for (by entity id), or null. */
	public static java.util.UUID player(AvatarRenderState state) {
		return ((AvatarIdentity) state).arctic$uuid();
	}

	/**
	 * Whether this player has cosmetics to draw. Performance mods that skip
	 * layers for players with nothing to draw (Polarium's crowd path) ask;
	 * it's a plain JDK interface so they needn't depend on each other.
	 */
	@Override
	public boolean test(AvatarRenderState state) {
		Look look = state.isInvisible ? null : ((AvatarIdentity) state).arctic$look();
		return look != null && !look.cosmetics.isEmpty();
	}

	@Override
	public void submit(PoseStack pose, SubmitNodeCollector collector, int light, AvatarRenderState state, float yRot, float xRot) {
		if (!state.isInvisible) {
			Canvas canvas = new Canvas(collector);
			// Looked up when the state was filled in.
			draw(pose, canvas, light, ((AvatarIdentity) state).arctic$look(),
					state.showCape && !state.chestEquipment.is(net.minecraft.world.item.Items.ELYTRA),
					state.capeFlap + state.capeLean * 0.5f, state.capeLean2 * 0.5f);
			drawLimbs(pose, canvas, light, player(state), state.skin.body().texturePath(),
					state.skin.model() == net.minecraft.world.entity.player.PlayerModelType.SLIM,
					new boolean[] {state.showRightSleeve, state.showLeftSleeve, state.showRightPants, state.showLeftPants, state.showJacket});
		}
	}
//#elif MC >= 1.21.2
public final class CosmeticsLayer extends RenderLayer<PlayerRenderState, PlayerModel> {
	public CosmeticsLayer(RenderLayerParent<PlayerRenderState, PlayerModel> parent) {
		super(parent);
	}

	@Override
	public void render(PoseStack pose, MultiBufferSource buffers, int light, PlayerRenderState state, float yRot, float xRot) {
		if (!state.isInvisible) {
			Canvas canvas = new Canvas(buffers);
			// Looked up when the state was filled in.
			draw(pose, canvas, light, ((AvatarIdentity) state).arctic$look(),
//#if MC >= 1.21.4
					state.showCape && !state.chestEquipment.is(net.minecraft.world.item.Items.ELYTRA),
//#else
					state.showCape && !state.chestItem.is(net.minecraft.world.item.Items.ELYTRA),
//#endif
					state.capeFlap + state.capeLean * 0.5f, state.capeLean2 * 0.5f);
			drawLimbs(pose, canvas, light, ((AvatarIdentity) state).arctic$uuid(), state.skin.texture(),
					state.skin.model() == net.minecraft.client.resources.PlayerSkin.Model.SLIM,
					new boolean[] {state.showRightSleeve, state.showLeftSleeve, state.showRightPants, state.showLeftPants, state.showJacket});
		}
	}
//#elif MC < 1.15
//#if MC >= 1.14
public final class CosmeticsLayer extends RenderLayer<AbstractClientPlayer, PlayerModel<AbstractClientPlayer>> {
//#else
// 1.13 has no layer class: a feature renderer is an interface the player renderer calls.
public final class CosmeticsLayer implements FeatureRenderer<AbstractClientPlayer> {
	private final PlayerRenderer renderer;
//#endif
	/** Players' looks found a moment ago: asked for every frame, kept for {@link #LOOK_REFRESH_MS}. */
	private static final long LOOK_REFRESH_MS = 250;
	private final java.util.Map<java.util.UUID, Found> found = new java.util.HashMap<>();
	private static final class Found {
		Look look;
		long at;
	}

	//#if MC >= 1.14
	public CosmeticsLayer(RenderLayerParent<AbstractClientPlayer, PlayerModel<AbstractClientPlayer>> parent) {
		super(parent);
	}
	//#else
	public CosmeticsLayer(PlayerRenderer renderer) {
		this.renderer = renderer;
	}

	/** Puts the lightmap coordinates back to the player's after a pass drew them full bright. */
	private static void restoreLight(AbstractClientPlayer player) {
		int light = player.getLightColor();
		com.mojang.blaze3d.platform.GLX.glMultiTexCoord2f(com.mojang.blaze3d.platform.GLX.GL_TEXTURE1, light % 65536, light / 65536);
	}
	//#endif

	/** Before 1.15 the layer draws in immediate mode on the matrix the player is already drawn with. */
	@Override
	public void render(AbstractClientPlayer player, float limbSwing, float limbSwingAmount, float partialTicks, float ageInTicks,
			float netHeadYaw, float headPitch, float scale) {
		if (player.isInvisible() || ArcticClient.looks() == null) {
			return;
		}
		java.util.UUID id = player.getUUID();
		long now = System.currentTimeMillis();
		Found entry = found.get(id);
		if (entry == null || now - entry.at > LOOK_REFRESH_MS) {
			if (entry == null) {
				if (found.size() > 256) {
					found.clear();
				}
				entry = new Found();
				found.put(id, entry);
			}
			entry.look = ArcticClient.looks().lookFor(id);
			entry.at = now;
			ArcticClient.looks().cosmetics().watch(id);
		}
		{
			PoseStack pose = new PoseStack();
			// The glow pass puts the lightmap back to the player's own afterwards.
			//#if MC >= 1.14
			Canvas canvas = new Canvas(() -> setLightColor(player));
			//#else
			Canvas canvas = new Canvas(() -> restoreLight(player));
			//#endif
			float[] cape = capeMotion(player, partialTicks, limbSwingAmount);
			draw(pose, canvas, 0, entry.look, showCape(player), cape[0], cape[1]);
			boolean slim = "slim".equals(player.getModelName());
			drawLimbs(pose, canvas, 0, id, player.getSkinTextureLocation(), slim, new boolean[] {
					player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.RIGHT_SLEEVE),
					player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.LEFT_SLEEVE),
					player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.RIGHT_PANTS_LEG),
					player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.LEFT_PANTS_LEG),
					player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.JACKET)});
		}
	}

	@Override
	//#if MC >= 1.14
	public boolean colorsOnDamage() {
	//#else
	public boolean combineTextures() {
	//#endif
		return false;
	}
//#else
public final class CosmeticsLayer extends RenderLayer<AbstractClientPlayer, PlayerModel<AbstractClientPlayer>> {
	/** Players' looks found a moment ago: asked for every frame, kept for {@link #LOOK_REFRESH_MS}. */
	private static final long LOOK_REFRESH_MS = 250;
	private final java.util.Map<java.util.UUID, Found> found = new java.util.HashMap<>();

	private static final class Found {
		Look look;
		long at;
	}

	public CosmeticsLayer(RenderLayerParent<AbstractClientPlayer, PlayerModel<AbstractClientPlayer>> parent) {
		super(parent);
	}

	@Override
	public void render(PoseStack pose, MultiBufferSource buffers, int light, AbstractClientPlayer player, float limbSwing,
			float limbSwingAmount, float partialTicks, float ageInTicks, float netHeadYaw, float headPitch) {
		if (player.isInvisible() || ArcticClient.looks() == null) {
			return;
		}
		java.util.UUID id = player.getUUID();
		long now = System.currentTimeMillis();
		Found entry = found.get(id);
		if (entry == null || now - entry.at > LOOK_REFRESH_MS) {
			if (entry == null) {
				if (found.size() > 256) {
					found.clear();
				}
				entry = new Found();
				found.put(id, entry);
			}
			entry.look = ArcticClient.looks().lookFor(id);
			entry.at = now;
			ArcticClient.looks().cosmetics().watch(id);
		}
		Canvas canvas = new Canvas(buffers);
		float[] cape = capeMotion(player, partialTicks, limbSwingAmount);
		draw(pose, canvas, light, entry.look, showCape(player), cape[0], cape[1]);
		//#if MC >= 1.20.2
		boolean slim = player.getSkin().model() == net.minecraft.client.resources.PlayerSkin.Model.SLIM;
		//#else
		boolean slim = "slim".equals(player.getModelName());
		//#endif
		drawLimbs(pose, canvas, light, id, getTextureLocation(player), slim, new boolean[] {
				player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.RIGHT_SLEEVE),
				player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.LEFT_SLEEVE),
				player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.RIGHT_PANTS_LEG),
				player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.LEFT_PANTS_LEG),
				player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.JACKET)});
	}
//#endif

//#if MC < 1.21.2
	/** Whether the cape is drawn: the player shows it, and no elytra (drawn with the cape's texture) covers it. */
	private static boolean showCape(AbstractClientPlayer player) {
		return player.isModelPartShown(net.minecraft.world.entity.player.PlayerModelPart.CAPE)
				&& !PlayerWings.hasElytra(player);
	}

	/**
	 * Vanilla's cape lift and sway (what its own cape layer computes from the player's smoothed
	 * cape position, the same numbers the state-based versions get in their render state):
	 * {lift in degrees, sway in degrees}.
	 */
	private static float[] capeMotion(AbstractClientPlayer p, float pt, float limbSwingAmount) {
		//#if MC >= 1.14
		double dx = lerp(pt, p.xCloakO, p.xCloak) - lerp(pt, p.xo, x(p));
		double dy = lerp(pt, p.yCloakO, p.yCloak) - lerp(pt, p.yo, y(p));
		double dz = lerp(pt, p.zCloakO, p.zCloak) - lerp(pt, p.zo, z(p));
		float body = net.minecraft.util.Mth.rotLerp(pt, p.yBodyRotO, p.yBodyRot);
		double sin = net.minecraft.util.Mth.sin(body * 0.017453292f);
		double cos = -net.minecraft.util.Mth.cos(body * 0.017453292f);
		float flap = net.minecraft.util.Mth.clamp((float) dy * 10f, -6f, 32f);
		float lean = Math.max(0f, net.minecraft.util.Mth.clamp((float) (dx * sin + dz * cos) * 100f, 0f, 150f));
		float sway = net.minecraft.util.Mth.clamp((float) (dx * cos - dz * sin) * 100f, -20f, 20f);
		flap += net.minecraft.util.Mth.sin((float) lerp(pt, p.walkDistO, p.walkDist) * 6f) * 32f * (float) lerp(pt, p.oBob, p.bob);
		//#if MC >= 1.15
		if (p.isCrouching()) {
		//#else
		if (p.isShiftKeyDown()) {
		//#endif
			flap += 25f;
		}
		return new float[] {flap + lean * 0.5f, sway * 0.5f};
		//#else
		return new float[] {limbSwingAmount * 20f, 0f};
		//#endif
	}

	//#if MC >= 1.14
	private static double lerp(float t, double a, double b) {
		return a + (b - a) * t;
	}

	private static double x(AbstractClientPlayer p) {
		//#if MC >= 1.15
		return p.getX();
		//#else
		return p.x;
		//#endif
	}

	private static double y(AbstractClientPlayer p) {
		//#if MC >= 1.15
		return p.getY();
		//#else
		return p.y;
		//#endif
	}

	private static double z(AbstractClientPlayer p) {
		//#if MC >= 1.15
		return p.getZ();
		//#else
		return p.z;
		//#endif
	}
	//#endif
//#endif

	/** Called inside the vanilla wing pass, using the same body matrix and lighting. */
	//#if MC >= 1.21.9
	public static void drawElytra(PoseStack pose, SubmitNodeCollector output, int light,
			com.arcticlauncher.client.looks.Looks.Elytra wings, com.arcticlauncher.client.looks.ElytraPose wingPose, boolean glint) {
		Canvas canvas = new Canvas(output);
	//#elif MC >= 1.15
	public static void drawElytra(PoseStack pose, MultiBufferSource output, int light,
			com.arcticlauncher.client.looks.Looks.Elytra wings, com.arcticlauncher.client.looks.ElytraPose wingPose, boolean glint) {
		Canvas canvas = new Canvas(output);
	//#else
	public static void drawElytra(com.arcticlauncher.client.looks.Looks.Elytra wings, com.arcticlauncher.client.looks.ElytraPose wingPose, boolean glint) {
		Canvas canvas = new Canvas(() -> {});
		PoseStack pose = new PoseStack();
		int light = 0;
	//#endif
		Emit emit = xf -> wings.model.emit(xf, light, wingPose);
		Identifier texture = com.arcticlauncher.mod.GfxImpl.look(wings.texture);
		canvas.base(pose, texture, emit);
		if (glint) {
			canvas.glint(pose, texture, emit);
		}
	}

	/** Where the quads go: a submit collector, or the buffers of the render types. */
	private interface Emit {
		void emit(Xform xf);
	}

	private static final class Canvas {
		//#if MC >= 1.21.9
		private final SubmitNodeCollector target;

		Canvas(SubmitNodeCollector target) {
			this.target = target;
		}

		void base(PoseStack pose, Identifier texture, Emit emit) {
			//#if MC >= 1.21.11
			target.submitCustomGeometry(pose, RenderTypes.entityTranslucent(texture), (p, out) -> emit.emit(new PoseXform(p, out)));
			//#else
			target.submitCustomGeometry(pose, RenderType.entityTranslucent(texture), (p, out) -> emit.emit(new PoseXform(p, out)));
			//#endif
		}

		/** The enchantment shimmer over the base pass, as vanilla's armor gets it. */
		void glint(PoseStack pose, Identifier texture, Emit emit) {
			//#if MC >= 26.3
			target.order(1).submitCustomGeometry(pose, RenderTypes.armorCutoutNoCullGlint(texture), (p, out) -> emit.emit(new PoseXform(p, out)));
			//#elif MC >= 1.21.11
			target.order(1).submitCustomGeometry(pose, RenderTypes.armorEntityGlint(), (p, out) -> emit.emit(new PoseXform(p, out)));
			//#else
			target.order(1).submitCustomGeometry(pose, RenderType.armorEntityGlint(), (p, out) -> emit.emit(new PoseXform(p, out)));
			//#endif
		}

		void glow(PoseStack pose, Identifier texture, Emit emit) {
			// Drawn after the base pass (as vanilla's own glowing layers are), or the base covers it.
			//#if MC >= 1.21.11 && MC < 26.1
			target.order(1).submitCustomGeometry(pose, CosmeticRenderTypes.GLOW_TYPE.apply(texture), (p, out) -> emit.emit(new PoseXform(p, out)));
			//#elif MC >= 1.21.11
			target.order(1).submitCustomGeometry(pose, RenderTypes.entityTranslucentEmissive(texture), (p, out) -> emit.emit(new PoseXform(p, out)));
			//#else
			target.order(1).submitCustomGeometry(pose, RenderType.entityTranslucentEmissive(texture), (p, out) -> emit.emit(new PoseXform(p, out)));
			//#endif
		}
		//#elif MC < 1.15
		private final Runnable restoreLight;

		Canvas(Runnable restoreLight) {
			this.restoreLight = restoreLight;
		}

		void base(PoseStack pose, Identifier texture, Emit emit) {
			submit(texture, emit, false);
		}

		/** The enchantment shimmer, drawn the way vanilla's armor layer draws it before 1.15. */
		void glint(PoseStack pose, Identifier texture, Emit emit) {
			org.lwjgl.opengl.GL11.glPushAttrib(org.lwjgl.opengl.GL11.GL_ALL_ATTRIB_BITS);
			net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
			float age = (System.currentTimeMillis() % 3600000L) / 50f;
			mc.getTextureManager().bind(Compat.id("minecraft", "textures/misc/enchanted_item_glint.png"));
			org.lwjgl.opengl.GL11.glEnable(org.lwjgl.opengl.GL11.GL_BLEND);
			org.lwjgl.opengl.GL11.glDepthFunc(org.lwjgl.opengl.GL11.GL_EQUAL);
			org.lwjgl.opengl.GL11.glDepthMask(false);
			org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL11.GL_LIGHTING);
			org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL11.GL_CULL_FACE);
			org.lwjgl.opengl.GL11.glBlendFunc(org.lwjgl.opengl.GL11.GL_SRC_COLOR, org.lwjgl.opengl.GL11.GL_ONE);
			for (int layer = 0; layer < 2; layer++) {
				org.lwjgl.opengl.GL11.glColor4f(0.38f, 0.19f, 0.608f, 1f);
				org.lwjgl.opengl.GL11.glMatrixMode(org.lwjgl.opengl.GL11.GL_TEXTURE);
				org.lwjgl.opengl.GL11.glLoadIdentity();
				org.lwjgl.opengl.GL11.glScalef(0.33333334f, 0.33333334f, 0.33333334f);
				org.lwjgl.opengl.GL11.glRotatef(30f - layer * 60f, 0f, 0f, 1f);
				org.lwjgl.opengl.GL11.glTranslatef(0f, age * (0.001f + layer * 0.003f) * 20f, 0f);
				org.lwjgl.opengl.GL11.glMatrixMode(org.lwjgl.opengl.GL11.GL_MODELVIEW);
				GlXform xf = new GlXform();
				org.lwjgl.opengl.GL11.glPushMatrix();
				org.lwjgl.opengl.GL11.glLoadIdentity();
				org.lwjgl.opengl.GL11.glBegin(org.lwjgl.opengl.GL11.GL_QUADS);
				try {
					emit.emit(xf);
				} finally {
					org.lwjgl.opengl.GL11.glEnd();
					org.lwjgl.opengl.GL11.glPopMatrix();
				}
			}
			org.lwjgl.opengl.GL11.glMatrixMode(org.lwjgl.opengl.GL11.GL_TEXTURE);
			org.lwjgl.opengl.GL11.glLoadIdentity();
			org.lwjgl.opengl.GL11.glMatrixMode(org.lwjgl.opengl.GL11.GL_MODELVIEW);
			org.lwjgl.opengl.GL11.glPopAttrib();
		}

		void glow(PoseStack pose, Identifier texture, Emit emit) {
			boolean lighting = org.lwjgl.opengl.GL11.glIsEnabled(org.lwjgl.opengl.GL11.GL_LIGHTING);
			com.mojang.blaze3d.platform.GlStateManager.disableLighting();
			com.mojang.blaze3d.platform.GLX.glMultiTexCoord2f(com.mojang.blaze3d.platform.GLX.GL_TEXTURE1, 240f, 240f);
			submit(texture, emit, true);
			restoreLight.run();
			if (lighting) {
				com.mojang.blaze3d.platform.GlStateManager.enableLighting();
			}
		}

		/** The quads go straight to GL, in view space, drawn with an identity model-view matrix. */
		private void submit(Identifier texture, Emit emit, boolean glowing) {
			net.minecraft.client.Minecraft.getInstance().getTextureManager().bind(texture);
			boolean cull = org.lwjgl.opengl.GL11.glIsEnabled(org.lwjgl.opengl.GL11.GL_CULL_FACE);
			com.mojang.blaze3d.platform.GlStateManager.disableCull();
			com.mojang.blaze3d.platform.GlStateManager.enableBlend();
			com.mojang.blaze3d.platform.GlStateManager.blendFunc(org.lwjgl.opengl.GL11.GL_SRC_ALPHA, org.lwjgl.opengl.GL11.GL_ONE_MINUS_SRC_ALPHA);
			GlXform xf = new GlXform();
			org.lwjgl.opengl.GL11.glPushMatrix();
			org.lwjgl.opengl.GL11.glLoadIdentity();
			org.lwjgl.opengl.GL11.glBegin(org.lwjgl.opengl.GL11.GL_QUADS);
			try {
				emit.emit(xf);
			} finally {
				org.lwjgl.opengl.GL11.glEnd();
				org.lwjgl.opengl.GL11.glPopMatrix();
			}
			org.lwjgl.opengl.GL11.glColor4f(1f, 1f, 1f, 1f);
			com.mojang.blaze3d.platform.GlStateManager.disableBlend();
			if (cull) {
				com.mojang.blaze3d.platform.GlStateManager.enableCull();
			}
		}
		//#else
		private final MultiBufferSource target;

		Canvas(MultiBufferSource target) {
			this.target = target;
		}

		void base(PoseStack pose, Identifier texture, Emit emit) {
			emit.emit(new PoseXform(pose.last(), target.getBuffer(RenderType.entityTranslucent(texture))));
		}

		void glint(PoseStack pose, Identifier texture, Emit emit) {
			//#if MC >= 1.16
			emit.emit(new PoseXform(pose.last(), target.getBuffer(RenderType.armorEntityGlint())));
			//#else
			emit.emit(new PoseXform(pose.last(), target.getBuffer(RenderType.entityGlint())));
			//#endif
		}

		void glow(PoseStack pose, Identifier texture, Emit emit) {
			//#if MC >= 1.19
			emit.emit(new PoseXform(pose.last(), target.getBuffer(RenderType.entityTranslucentEmissive(texture))));
			//#else
			// Before 1.19 only the additive "eyes" type glows.
			emit.emit(new PoseXform(pose.last(), target.getBuffer(RenderType.eyes(texture))));
			//#endif
		}
		//#endif
	}

	private void draw(PoseStack pose, Canvas canvas, int light, Look look, boolean showCape, float capeLift, float capeSway) {
		if (look == null || look.cosmetics.isEmpty() || ArcticClient.looks() == null) {
			return;
		}
		Cosmetics cosmetics = ArcticClient.looks().cosmetics();
		float t = ArcticClient.config().reduceCapeMotion ? 0f : CuboidModel.Piece.time();
		for (String worn : look.cosmetics) {
			Cosmetics.Item item = cosmetics.drawable(worn);
			if (item == null) {
				continue;
			}
			boolean grounded = "aura".equals(item.slot);
			com.arcticlauncher.client.looks.Fit fit = look.fit(worn);
			MeshModels.Baked sculpted = MeshModels.get(worn);
			if (sculpted != null) {
				drawMesh(pose, canvas, light, sculpted, fit, showCape, grounded);
				continue;
			}
			CosmeticModels.Baked baked = CosmeticModels.get(worn);
			if (baked == null) {
				continue;
			}
			for (CuboidModel.Piece piece : baked.pieces) {
				boolean cape = piece.attach == Attach.CAPE;
				if (cape && !showCape) {
					continue;
				}
				pose.pushPose();
				if (piece.attach != Attach.GROUND && !(grounded && piece.attach == Attach.BODY)) {
					place(part(piece.attach), pose);
				}
				if (cape) {
					placeCape(pose, capeLift, capeSway);
				}
				fit(pose, fit);
				canvas.base(pose, baked.texture, xf -> piece.emit(xf, light, t));
				if (baked.glow != null) {
					canvas.glow(pose, baked.glow, xf -> piece.emit(xf, CosmeticModels.fullBright(), t));
				}
				pose.popPose();
			}
		}
	}

	/** Vanilla cape lift and sway, turned around the design's collar hinge. */
	private static void placeCape(PoseStack pose, float lift, float sway) {
		float pitch = (float) Math.toRadians(Math.max(-5f, Math.min(65f, lift)));
		float side = (float) Math.toRadians(Math.max(-25f, Math.min(25f, sway)));
		pose.translate(0, 0, Attach.CAPE_HINGE);
		Compat.turnZYX(pose, pitch, 0, 0);
		Compat.turnZYX(pose, 0, -side, side);
		pose.translate(0, 0, -Attach.CAPE_HINGE);
	}

	/**
	 * Limbs an expressive emote bends (the game's own limb is hidden meanwhile, see
	 * PlayerModelEmoteMixin): drawn in two halves from the player's skin. {@code outer}: whether the
	 * right sleeve, left sleeve, right and left trouser leg and jacket are shown.
	 */
	private void drawLimbs(PoseStack pose, Canvas canvas, int light, java.util.UUID id, Identifier skin, boolean slim, boolean[] outer) {
		if (id == null || ArcticClient.looks() == null) {
			return;
		}
		Cosmetics.Playing playing = ArcticClient.looks().cosmetics().playingFor(id);
		com.arcticlauncher.client.looks.Animation animation = playing == null ? null : playing.emote.animation;
		if (animation == null || !com.arcticlauncher.client.looks.SkinLimbs.bends(animation)) {
			return;
		}
		float t = playing.seconds();
		for (com.arcticlauncher.client.looks.SkinLimbs.Limb limb : com.arcticlauncher.client.looks.SkinLimbs.Limb.values()) {
			if (!com.arcticlauncher.client.looks.SkinLimbs.bends(animation, limb)) {
				continue;
			}
			com.arcticlauncher.client.looks.CuboidModel.Piece piece = com.arcticlauncher.client.looks.SkinLimbs.piece(limb, slim, outer[limb.ordinal()]);
			com.arcticlauncher.client.looks.Animation bend = animation.only(limb.joint);
			pose.pushPose();
			place(part(limb.attach), pose);
			canvas.base(pose, skin, xf -> piece.emit(xf, light, bend, t));
			pose.popPose();
		}
	}

	/** A sculpted cosmetic: each part it follows, its idle animation (at rest when motion is frozen), and its glow. */
	private void drawMesh(PoseStack pose, Canvas canvas, int light, MeshModels.Baked sculpted, com.arcticlauncher.client.looks.Fit fit, boolean showCape, boolean grounded) {
		boolean animate = !ArcticClient.config().reduceCapeMotion;
		for (com.arcticlauncher.client.looks.MeshDraw.Group group : sculpted.groups) {
			if (group.attach == Attach.CAPE && !showCape) {
				continue;
			}
			pose.pushPose();
			if (group.attach != Attach.GROUND && !(grounded && group.attach == Attach.BODY)) {
				place(part(group.attach), pose);
			}
			fit(pose, fit);
			for (int primitive : sculpted.primitives(group)) {
				canvas.base(pose, sculpted.textureOf(primitive), xf -> sculpted.emit(primitive, group.attach, animate, xf, light, false));
				Identifier glow = sculpted.emissiveOf(primitive);
				if (glow != null) {
					canvas.glow(pose, glow, xf -> sculpted.emit(primitive, group.attach, animate, xf, light, true));
				}
				if (animate && sculpted.mesh.sheen != null) {
					// The travelling light: the same triangles, full bright, tinted by the band.
					canvas.glow(pose, sculpted.white, xf -> com.arcticlauncher.client.looks.MeshDraw.emitSheen(sculpted.mesh, primitive, group.attach, xf));
				}
			}
			pose.popPose();
		}
	}

	/** Where its wearer moved it: in the part's own space (px / 16), mirrored across the body for the other side. */
	private static void fit(PoseStack pose, com.arcticlauncher.client.looks.Fit fit) {
		if (!fit.moves()) {
			return;
		}
		pose.translate(0, fit.dy() / 16.0, fit.dz() / 16.0);
		if (fit.mirror) {
			// The render types draw both sides, so the mirrored faces still show.
			pose.scale(-1f, 1f, 1f);
		}
	}

	/** Moves the pose to where the model part is and turns it as the part is. */
	private static void place(ModelPart part, PoseStack pose) {
		//#if MC >= 1.15
		part.translateAndRotate(pose);
		//#else
		// A model part's pixels are 1/16 of a block.
		part.translateTo(0.0625f);
		//#endif
	}

	private ModelPart part(Attach attach) {
		//#if MC >= 1.21.2
		PlayerModel model = getParentModel();
		//#else
		//#if MC >= 1.14
		PlayerModel<AbstractClientPlayer> model = getParentModel();
		//#else
		PlayerModel model = renderer.getModel();
		//#endif
		//#endif
		switch (attach) {
			case HEAD:
				return model.head;
			case RIGHT_ARM:
				return model.rightArm;
			case LEFT_ARM:
				return model.leftArm;
			case RIGHT_LEG:
				return model.rightLeg;
			case LEFT_LEG:
				return model.leftLeg;
			default:
				return model.body;
		}
	}
}
