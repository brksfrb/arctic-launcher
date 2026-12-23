//#if MC >= 26.3
package com.arcticlauncher.mod;

import com.mojang.serialization.Lifecycle;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.BootstrapContext;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.component.CookingFuel;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootPredicates;
import net.minecraft.world.level.storage.loot.providers.number.ints.ConditionalValue;
import net.minecraft.world.level.storage.loot.providers.number.ints.ConstantValue;
import net.minecraft.world.level.storage.loot.providers.number.ints.ContextIntProvider;
import net.minecraft.world.level.storage.loot.providers.number.ints.ContextIntProviders;
import net.minecraft.world.level.storage.loot.providers.number.ints.Quotient;
import net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt;

/**
 * A fuel's burn time on 26.3+, where it is the item's cooking_fuel component. Vanilla fuels hold a
 * reference to a context int provider (cooking/time_coal ...), and resolving one the game's way needs a
 * server loot context. That registry is not synced to a client, so this reads the provider's definition
 * itself: from the integrated server's registry when there is one (it has the world's data packs), else
 * from vanilla's own built-in definitions. The provider halves the time in a smoker or blast furnace
 * through a fast_furnace condition; this takes the normal branch, since FuelInfo applies that itself.
 */
final class FuelBurn {
	private FuelBurn() {}

	/** Vanilla's definitions by key, built once from the game's own bootstrap; empty if that fails. */
	private static volatile Map<ResourceKey<ContextIntProvider>, ContextIntProvider> builtIn;

	/** The burn ticks in an ordinary furnace; 0 when it is no fuel or cannot be told. */
	static int normalBurnTicks(CookingFuel fuel) {
		if (fuel == null) {
			return 0;
		}
		int ticks = resolve(fuel.burnTime());
		return Math.max(0, ticks);
	}

	private static int resolve(ResolvableInt value) {
		if (value instanceof ResolvableInt.Constant) {
			return ((ResolvableInt.Constant) value).value();
		}
		if (value instanceof ResolvableInt.Reference) {
			ContextIntProvider provider = provider(((ResolvableInt.Reference) value).key());
			return provider == null ? 0 : eval(provider, 0);
		}
		return 0;
	}

	private static ContextIntProvider provider(ResourceKey<ContextIntProvider> key) {
		try {
			net.minecraft.server.MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
			if (server != null) {
				Registry<ContextIntProvider> registry = server.registryAccess().lookup(Registries.CONTEXT_INT_PROVIDER).orElse(null);
				if (registry != null) {
					Holder.Reference<ContextIntProvider> holder = registry.get(key).orElse(null);
					if (holder != null && holder.isBound()) {
						return holder.value();
					}
				}
			}
		} catch (RuntimeException | LinkageError e) {
			// Fall through to the built-in definitions.
		}
		return builtIn().get(key);
	}

	/** A provider's value for an ordinary furnace; 0 for a kind it does not know (so: no fuel, never a wrong number). */
	static int eval(ContextIntProvider provider, int depth) {
		if (depth > 16) {
			return 0;
		}
		if (provider instanceof ConstantValue) {
			return ((ConstantValue) provider).value();
		}
		if (provider instanceof Quotient) {
			Quotient q = (Quotient) provider;
			int right = evalHolder(q.right(), depth);
			return right == 0 ? 0 : evalHolder(q.left(), depth) / right;
		}
		if (provider instanceof ConditionalValue) {
			// The condition is fast_furnace: false for a furnace.
			return evalHolder(((ConditionalValue) provider).onFalse(), depth);
		}
		return 0;
	}

	private static int evalHolder(Holder<ContextIntProvider> holder, int depth) {
		return holder == null || !holder.isBound() ? 0 : eval(holder.value(), depth + 1);
	}

	private static Map<ResourceKey<ContextIntProvider>, ContextIntProvider> builtIn() {
		Map<ResourceKey<ContextIntProvider>, ContextIntProvider> map = builtIn;
		if (map == null) {
			synchronized (FuelBurn.class) {
				map = builtIn;
				if (map == null) {
					map = build();
					builtIn = map;
				}
			}
		}
		return map;
	}

	/** Runs vanilla's own definitions (ContextIntProviders.bootstrap) into a scratch registry. */
	private static Map<ResourceKey<ContextIntProvider>, ContextIntProvider> build() {
		Map<ResourceKey<ContextIntProvider>, ContextIntProvider> out = new HashMap<>();
		try {
			MappedRegistry<ContextIntProvider> ints = new MappedRegistry<>(Registries.CONTEXT_INT_PROVIDER, Lifecycle.stable());
			MappedRegistry<LootItemCondition> predicates = new MappedRegistry<>(Registries.PREDICATE, Lifecycle.stable());
			// Any condition will do: it is only held, and the normal branch never runs it.
			predicates.register(LootPredicates.FAST_FURNACE, AnyOfCondition.anyOf().build(), RegistrationInfo.BUILT_IN);
			ContextIntProviders.bootstrap(new BootstrapContext<ContextIntProvider>() {
				@Override
				public Holder.Reference<ContextIntProvider> register(ResourceKey<ContextIntProvider> key, ContextIntProvider value) {
					return ints.register(key, value, RegistrationInfo.BUILT_IN);
				}

				@Override
				@SuppressWarnings("unchecked")
				public <S> HolderGetter<S> lookup(ResourceKey<? extends Registry<? extends S>> registry) {
					if ((Object) registry == Registries.PREDICATE) {
						return (HolderGetter<S>) predicates;
					}
					if ((Object) registry == Registries.BLOCK) {
						return (HolderGetter<S>) BuiltInRegistries.BLOCK;
					}
					throw new IllegalStateException("no " + registry);
				}

				@Override
				public <S> Stream<Holder.Reference<S>> listContextElements(ResourceKey<? extends Registry<? extends S>> registry) {
					return Stream.empty();
				}
			});
			// Freezing is what binds each holder to its value.
			predicates.freeze();
			ints.freeze();
			for (Map.Entry<ResourceKey<ContextIntProvider>, ContextIntProvider> e : ints.entrySet()) {
				out.put(e.getKey(), e.getValue());
			}
		} catch (RuntimeException | LinkageError e) {
			// No built-in table: such fuels read as no fuel.
		}
		return out;
	}
}
//#endif
