package com.arcticlauncher.forge;

import com.arcticlauncher.legacy.ArcticLegacy;
import com.arcticlauncher.legacy.LegacyHooks;
import com.arcticlauncher.legacy.mixin.MinecraftClientAccountAccess;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.relauncher.Side;
import net.minecraft.client.MinecraftClient;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;

/**
 * Arctic Client on Forge 1.7.10: Forge loads this as the mod, and it starts the same client the Legacy
 * Fabric build starts (mod/forge/build_forge.py remaps the whole jar to Forge's names; the jar's tweaker,
 * mod/forge/boot17, sees to Mixin before that).
 *
 * Forge draws the in-game HUD with its own GuiIngameForge, which replaces the game's render method that the
 * Legacy Fabric build hooks: the HUD widgets, notices, crosshair and F3 text go through Forge's overlay events
 * here instead, and the tab list through {@code PlayerListHudMixin} (this flavour's own).
 *
 * {@code acceptableRemoteVersions = "*"}: the client joins servers that don't have it (all of them).
 */
@Mod(modid = "arctic", name = "Arctic Client", version = "1.0.0", acceptedMinecraftVersions = "[1.7.10]",
		acceptableRemoteVersions = "*")
public final class ArcticForge {
	@Mod.EventHandler
	public void init(FMLInitializationEvent event) {
		// 1.7.10's @Mod has no clientSideOnly: in a server's mods folder the jar does nothing.
		if (event.getSide() != Side.CLIENT) {
			return;
		}
		// Without its mixins (Mixin could not load them) the client would crash at the first thing it asks of the game.
		if (!((Object) MinecraftClient.getInstance() instanceof MinecraftClientAccountAccess)) {
			ArcticLegacy.LOG.error("[Arctic] The Arctic Client is off: its mixins were not applied (see the log above)");
			return;
		}
		new ArcticLegacy().onInitializeClient();
		MinecraftForge.EVENT_BUS.register(this);
	}

	/** Arctic's own crosshair replaces the game's when it is on. */
	@SubscribeEvent
	public void overlayPre(RenderGameOverlayEvent.Pre event) {
		if (event.type == RenderGameOverlayEvent.ElementType.CROSSHAIRS && LegacyHooks.ownCrosshair()) {
			event.setCanceled(true);
		}
	}

	/** The Debug Screen mod: the F3 lines (the game's, Forge's and other mods'), styled. Last, so every mod has added its own. */
	@SubscribeEvent(priority = EventPriority.LOWEST)
	public void overlayText(RenderGameOverlayEvent.Text event) {
		if (ForgeDebugScreen.draw(event.left, event.right)) {
			event.setCanceled(true);
		}
	}

	/** The HUD widgets and notices, over everything the game drew. */
	@SubscribeEvent
	public void overlayPost(RenderGameOverlayEvent.Post event) {
		if (event.type == RenderGameOverlayEvent.ElementType.ALL) {
			LegacyHooks.renderHud();
		}
	}
}
