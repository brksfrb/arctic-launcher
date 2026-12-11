//#if MC < 1.9
package com.arcticlauncher.legacy.mixin;

import com.arcticlauncher.legacy.ArcticLegacy;
import com.arcticlauncher.legacy.LegacyVanillaFixes;
import java.io.File;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.packet.c2s.play.ResourcePackStatusC2SPacket;
import net.minecraft.network.packet.s2c.play.ResourcePackSendS2CPacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A server could send level://../&lt;path&gt; (or a file: address) as its resource pack, learn from the answer
 * whether that file exists on the player's computer, and have it loaded. Anything but http, https and a world's
 * own pack is answered as a failed download, as 1.9 and newer do.
 */
@Mixin(ClientPlayNetworkHandler.class)
abstract class ServerPackUrlMixin {
	@Shadow
	@Final
	private ClientConnection connection;

	@Inject(method = "onResourcePackSend", at = @At("HEAD"), cancellable = true)
	private void arctic$refusePathEscape(ResourcePackSendS2CPacket packet, CallbackInfo ci) {
		if (!LegacyVanillaFixes.on()) {
			return;
		}
		File saves = new File(MinecraftClient.getInstance().runDirectory, "saves");
		if (!LegacyVanillaFixes.packUrlAllowed(packet.getURL(), saves)) {
			ArcticLegacy.LOG.warn("refused a server resource pack address that could reach other files");
			connection.send(new ResourcePackStatusC2SPacket(packet.getHash(), ResourcePackStatusC2SPacket.Status.FAILED_DOWNLOAD));
			ci.cancel();
		}
	}
}
//#endif
