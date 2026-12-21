package com.arcticlauncher.legacy.mixin;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The game's main framebuffer, which is private. A high-res screenshot swaps its own framebuffer in for the one frame,
 * so every pass that binds {@code getFramebuffer()} again mid-frame (outline and post-effect passes) draws into it.
 */
@Mixin(MinecraftClient.class)
public interface MinecraftClientFramebufferAccess {
	@Accessor("fbo")
	Framebuffer arctic$getFramebuffer();

	@Accessor("fbo")
	void arctic$setFramebuffer(Framebuffer framebuffer);
}
