//#if MC >= 1.14
// i18n-ignore-file: debug log text only, never shown in the game.
package com.arcticlauncher.mod.mixin;

import com.arcticlauncher.mod.ScreenCloseDebug;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundOpenBookPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundOpenSignEditorPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * DEBUG ONLY (fix/263-screen-autoclose): marks the server packets that open or close screens, so a screen
 * they close or replace is logged with the packet. Never cancels or changes a packet or its handling.
 */
@Mixin(ClientPacketListener.class)
abstract class ScreenPacketLogMixin {
	@Inject(method = "handleContainerClose", at = @At("HEAD"))
	private void arctic$closeStart(ClientboundContainerClosePacket packet, CallbackInfo ci) {
		//#if MC >= 1.17
		String id = String.valueOf(packet.getContainerId());
		//#else
		String id = "?"; // No getter before 1.17.
		//#endif
		ScreenCloseDebug.packetStart("ContainerClose id=" + id + " (open container id=" + ScreenCloseDebug.openContainerId() + ")");
	}

	@Inject(method = "handleContainerClose", at = @At("RETURN"))
	private void arctic$closeEnd(ClientboundContainerClosePacket packet, CallbackInfo ci) {
		ScreenCloseDebug.packetEnd();
	}

	@Inject(method = "handleOpenScreen", at = @At("HEAD"))
	private void arctic$openStart(ClientboundOpenScreenPacket packet, CallbackInfo ci) {
		String title = String.valueOf(packet.getTitle());
		ScreenCloseDebug.packetStart("OpenScreen id=" + packet.getContainerId() + " title="
				+ (title.length() > 160 ? title.substring(0, 160) + "..." : title));
	}

	@Inject(method = "handleOpenScreen", at = @At("RETURN"))
	private void arctic$openEnd(ClientboundOpenScreenPacket packet, CallbackInfo ci) {
		ScreenCloseDebug.packetEnd();
	}

	@Inject(method = "handleOpenSignEditor", at = @At("HEAD"))
	private void arctic$signStart(ClientboundOpenSignEditorPacket packet, CallbackInfo ci) {
		ScreenCloseDebug.packetStart("OpenSignEditor");
	}

	@Inject(method = "handleOpenSignEditor", at = @At("RETURN"))
	private void arctic$signEnd(ClientboundOpenSignEditorPacket packet, CallbackInfo ci) {
		ScreenCloseDebug.packetEnd();
	}

	@Inject(method = "handleOpenBook", at = @At("HEAD"))
	private void arctic$bookStart(ClientboundOpenBookPacket packet, CallbackInfo ci) {
		ScreenCloseDebug.packetStart("OpenBook");
	}

	@Inject(method = "handleOpenBook", at = @At("RETURN"))
	private void arctic$bookEnd(ClientboundOpenBookPacket packet, CallbackInfo ci) {
		ScreenCloseDebug.packetEnd();
	}
}
//#endif
