package com.arcticlauncher.mod.mixin;

//#if MC >= 1.16 && MC < 26.1
import com.arcticlauncher.mod.EffectsPack;
import java.util.Arrays;
import net.minecraft.client.resources.ClientPackSource;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.RepositorySource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Adds the required badge/effects pack to client resource repositories (1.16-1.21.11). */
@Mixin(PackRepository.class)
abstract class EffectsPackMixin {
	// Before 1.19.3 the convenience constructor delegates to this one. Inject once,
	// rather than adding the pack source twice while that constructor chain runs.
	@ModifyVariable(method =
			//#if MC >= 1.19.3
			"<init>([Lnet/minecraft/server/packs/repository/RepositorySource;)V",
			//#else
			"<init>(Lnet/minecraft/server/packs/repository/Pack$PackConstructor;[Lnet/minecraft/server/packs/repository/RepositorySource;)V",
			//#endif
			at = @At("HEAD"), argsOnly = true)
	private static RepositorySource[] arctic$sources(RepositorySource[] sources) {
		boolean client = Arrays.stream(sources).anyMatch(s -> s instanceof ClientPackSource);
		if (!client) {
			return sources;
		}
		RepositorySource[] more = Arrays.copyOf(sources, sources.length + 1);
		more[sources.length] = new EffectsPack();
		return more;
	}
}
//#endif
