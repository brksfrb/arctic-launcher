package com.arcticlauncher.legacy.forge;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import net.minecraft.launchwrapper.IClassTransformer;
import net.minecraft.launchwrapper.Launch;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.spongepowered.asm.lib.tree.AbstractInsnNode;
import org.spongepowered.asm.lib.tree.AnnotationNode;
import org.spongepowered.asm.lib.tree.ClassNode;
import org.spongepowered.asm.lib.tree.MethodInsnNode;
import org.spongepowered.asm.lib.tree.MethodNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Arctic's Mixin plugin on Forge 1.7.10. Mixin can be any build here (ArcticTweaker), and those differ in where their
 * ASM's ClassNode is: like MixinExtras, this class is in the jar once for each (build_forge.py makes the copies), in
 * the MixinExtras jars.
 */
public final class Forge17MixinPlugin implements IMixinConfigPlugin {
	/** Transformers that may see a class more than once: Forge's own, Mixin's, and what CodeChicken's mods share. */
	private static final String[] REPEATABLE = {"cpw.mods.fml.common.asm.", "net.minecraftforge.", "org.spongepowered.asm.",
			"codechicken.core.asm.", "codechicken.lib.asm."};
	/** NotEnoughItems' stops the game when it sees GuiContainer twice. */
	private static final String NEI = "codechicken.nei.asm.NEITransformer";

	/**
	 * How Mixin names the hooks it copies into a class ("redirect$abc000$arctic$name"). MixinExtras' (wrapOperation$...)
	 * are not among them: they are put in later than this can look.
	 */
	private static final Pattern HOOK = Pattern.compile("(handler|redirect|modify|constant|localvar|args)\\$\\w+\\$.*");
	private static final Logger LOG = LogManager.getLogger("Arctic");

	@Override
	public void onLoad(String mixinPackage) {
		keepTransformersToOneRun();
	}

	/**
	 * To learn what a class looks like, Mixin runs the other mods' transformers on it before the game loads it (and they
	 * run again). Many of 1.7.10's can't do a class twice. UniMixins keeps them out of that first run (its Mixingasm);
	 * with Arctic's Mixin they are kept out here, by the same rule. With another mod's Mixin that has no such rule
	 * only NEI's is, which Arctic's inventory hooks would break: the rest is as the pack was made to work.
	 */
	private static void keepTransformersToOneRun() {
		if (Launch.classLoader.getResource("makamys/mixingasm/Mixingasm.class") != null) {
			return;
		}
		boolean all = Boolean.TRUE.equals(Launch.blackboard.get("arctic.mixin"));
		for (IClassTransformer transformer : new ArrayList<IClassTransformer>(Launch.classLoader.getTransformers())) {
			String name = transformer.getClass().getName();
			if (NEI.equals(name) || all && !repeatable(name)) {
				MixinEnvironment.getCurrentEnvironment().addTransformerExclusion(name);
			}
		}
	}

	private static boolean repeatable(String name) {
		for (String prefix : REPEATABLE) {
			if (name.startsWith(prefix)) {
				return true;
			}
		}
		return false;
	}

	@Override
	public String getRefMapperConfig() {
		return null;
	}

	@Override
	public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
		return true;
	}

	@Override
	public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
	}

	@Override
	public List<String> getMixins() {
		return null;
	}

	@Override
	public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
	}

	/** Logs the mixin's hooks that found no place in the class: another mod changed or took it. */
	@Override
	public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
		Set<String> called = null;
		for (MethodNode method : targetClass.methods) {
			if (!HOOK.matcher(method.name).matches() || !from(method, mixinClassName)) {
				continue;
			}
			if (called == null) {
				called = called(targetClass);
			}
			if (!called.contains(method.name)) {
				LOG.warn("[Arctic] {} has no place for {} of {} (another mod changed it?): that part is off", targetClassName,
						method.name.substring(method.name.indexOf('$', method.name.indexOf('$') + 1) + 1),
						mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1));
			}
		}
	}

	/** Whether Mixin put the method there from this mixin (it notes that on each). */
	private static boolean from(MethodNode method, String mixin) {
		if (method.visibleAnnotations != null) {
			for (AnnotationNode note : method.visibleAnnotations) {
				if (note.desc.endsWith("/MixinMerged;") && note.values != null && note.values.contains(mixin)) {
					return true;
				}
			}
		}
		return false;
	}

	private static Set<String> called(ClassNode type) {
		Set<String> names = new HashSet<String>();
		for (MethodNode method : type.methods) {
			for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode) {
					names.add(((MethodInsnNode) insn).name);
				}
			}
		}
		return names;
	}
}
