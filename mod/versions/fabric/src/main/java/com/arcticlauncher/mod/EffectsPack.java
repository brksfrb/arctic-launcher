package com.arcticlauncher.mod;

//#if MC >= 1.16 && MC < 26.1
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Consumer;
import net.fabricmc.loader.api.FabricLoader;
//#if MC >= 1.20.5
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackSelectionConfig;
//#endif
import net.minecraft.server.packs.PackType;
//#if MC >= 1.19.3
import net.minecraft.server.packs.PathPackResources;
//#endif
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.repository.RepositorySource;

/**
 * The required client pack before 26.1: badge fonts on every version with custom text fonts,
 * plus motion-blur effects from 1.21.6. Always on, below user packs, without Fabric Resource Loader.
 */
public final class EffectsPack implements RepositorySource {
	@Override
	public void loadPacks(Consumer<Pack> out
			//#if MC < 1.19.3
			, Pack.PackConstructor constructor
			//#endif
	) {
		Optional<Path> root = FabricLoader.getInstance()
				.getModContainer(ArcticMod.ID)
				.flatMap(mod -> mod.findPath("resourcepacks/client"));
		if (!root.isPresent()) {
			return;
		}
		//#if MC >= 1.20.5
		PackLocationInfo info = new PackLocationInfo("arctic_client", Compat.literal("Arctic Client"), PackSource.BUILT_IN, Optional.empty());
		Pack pack = Pack.readMetaAndCreate(info, new PathPackResources.PathResourcesSupplier(root.get()), PackType.CLIENT_RESOURCES,
				new PackSelectionConfig(true, Pack.Position.BOTTOM, true));
		//#elif MC >= 1.20.2
		Pack pack = Pack.readMetaAndCreate("arctic_client", Compat.literal("Arctic Client"), true,
				new PathPackResources.PathResourcesSupplier(root.get(), true), PackType.CLIENT_RESOURCES, Pack.Position.BOTTOM, PackSource.BUILT_IN);
		//#elif MC >= 1.19.3
		Pack pack = Pack.readMetaAndCreate("arctic_client", Compat.literal("Arctic Client"), true,
				id -> new PathPackResources(id, root.get(), true), PackType.CLIENT_RESOURCES, Pack.Position.BOTTOM, PackSource.BUILT_IN);
		//#else
		Pack pack = Pack.create("arctic_client", true, () -> new ClientPackResources(root.get()),
				constructor, Pack.Position.BOTTOM, PackSource.BUILT_IN);
		//#endif
		if (pack != null) {
			out.accept(pack);
		}
	}
}
//#endif
