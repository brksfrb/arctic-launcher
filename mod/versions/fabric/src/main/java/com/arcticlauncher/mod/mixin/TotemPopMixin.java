package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.feature.TotemPopCounter;
import com.arcticlauncher.mod.Compat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Listens for entity event 35 (Totem of Undying pop) and entity event 3 (death)
 * so {@link TotemPopCounter} updates immediately on every pop and resets cleanly on death.
 */
@Mixin(ClientPacketListener.class)
abstract class TotemPopMixin {
	@Inject(method = "handleEntityEvent", at = @At("TAIL"))
	private void arctic$totemPop(ClientboundEntityEventPacket packet, CallbackInfo ci) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || !mc.isSameThread()) {
			return;
		}
		ClientLevel level = mc.level;
		if (level == null) {
			return;
		}
		Platform platform = ArcticClient.platform();
		TotemPopCounter.syncWorld(platform != null ? platform.worldKey() : "");
		byte event = packet.getEventId();
		if (event != 35 && event != 3) {
			return;
		}
		Entity entity = packet.getEntity(level);
		if (!(entity instanceof Player)) {
			return;
		}
		Player player = (Player) entity;
		boolean self = player == mc.player;
		String line = event == 35
				? TotemPopCounter.onPop(player.getUUID(), player.getScoreboardName(), self)
				: TotemPopCounter.onDeath(player.getUUID(), player.getScoreboardName(), self);
		if (line != null && mc.gui != null) {
			//#if MC >= 26.2
			mc.gui.hud.getChat().addClientSystemMessage(Compat.literal(line));
			//#elif MC >= 26.1
			mc.gui.getChat().addClientSystemMessage(Compat.literal(line));
			//#else
			mc.gui.getChat().addMessage(Compat.literal(line));
			//#endif
		}
	}
}
