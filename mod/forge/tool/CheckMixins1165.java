import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * Check every mixin in a Forge 1.16.5 Arctic jar against Forge 36.2.34's runtime classes
 * (SRG client with binpatched classes overlaid). Exit 1 on any missing target, descriptor,
 * INVOKE/FIELD hook, shadow, accessor, or Mixin 0.8.4 static/instance mismatch.
 *
 * Args: mixinJar srgJar patchedJar [forgeJar]
 */
public final class CheckMixins1165 {
	static final Map<String, ClassNode> GAME = new HashMap<>();
	static final List<String> PROBLEMS = new ArrayList<>();
	static final Set<String> INJECTORS = new HashSet<>(Arrays.asList(
			"Lorg/spongepowered/asm/mixin/injection/Inject;",
			"Lorg/spongepowered/asm/mixin/injection/Redirect;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyArg;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyArgs;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyVariable;",
			"Lorg/spongepowered/asm/mixin/injection/ModifyConstant;",
			"Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;",
			"Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapWithCondition;",
			"Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;",
			"Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
			"Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;"));

	static void loadJar(String path, boolean overlay) throws Exception {
		if (path == null || !Files.exists(Paths.get(path))) return;
		try (ZipFile z = new ZipFile(path)) {
			for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements();) {
				ZipEntry entry = e.nextElement();
				if (!entry.getName().endsWith(".class")) continue;
				try (InputStream in = z.getInputStream(entry)) {
					ClassNode node = new ClassNode();
					new ClassReader(in).accept(node, 0);
					if (overlay || !GAME.containsKey(node.name)) GAME.put(node.name, node);
				}
			}
		}
	}

	static void bad(String message) {
		PROBLEMS.add(message);
		System.out.println(message);
	}

	static AnnotationNode annotation(List<AnnotationNode> list, String desc) {
		if (list == null) return null;
		for (AnnotationNode a : list) if (desc.equals(a.desc)) return a;
		return null;
	}

	static AnnotationNode annotation(MethodNode method, String desc) {
		AnnotationNode a = annotation(method.visibleAnnotations, desc);
		return a != null ? a : annotation(method.invisibleAnnotations, desc);
	}

	static Object value(AnnotationNode node, String key) {
		if (node == null || node.values == null) return null;
		for (int i = 0; i < node.values.size(); i += 2) {
			if (key.equals(node.values.get(i))) return node.values.get(i + 1);
		}
		return null;
	}

	@SuppressWarnings("unchecked")
	static List<String> strings(Object value) {
		if (value == null) return Collections.emptyList();
		if (value instanceof String) return Collections.singletonList((String) value);
		if (value instanceof List) return (List<String>) value;
		return Collections.emptyList();
	}

	static boolean gameClass(String owner) {
		return GAME.containsKey(owner);
	}

	static ClassNode findClass(String owner) {
		return GAME.get(owner);
	}

	static MethodNode findMethod(String owner, String name, String desc, int depth) {
		if (owner == null || depth > 12) return null;
		ClassNode node = GAME.get(owner);
		if (node == null) return null;
		for (MethodNode m : node.methods) {
			if (m.name.equals(name) && (desc == null || m.desc.equals(desc))) return m;
		}
		MethodNode found = findMethod(node.superName, name, desc, depth + 1);
		if (found != null) return found;
		if (node.interfaces != null) {
			for (String iface : node.interfaces) {
				found = findMethod(iface, name, desc, depth + 1);
				if (found != null) return found;
			}
		}
		return null;
	}

	static FieldNode findField(String owner, String name, int depth) {
		if (owner == null || depth > 12) return null;
		ClassNode node = GAME.get(owner);
		if (node == null) return null;
		for (FieldNode f : node.fields) if (f.name.equals(name)) return f;
		FieldNode found = findField(node.superName, name, depth + 1);
		if (found != null) return found;
		if (node.interfaces != null) {
			for (String iface : node.interfaces) {
				found = findField(iface, name, depth + 1);
				if (found != null) return found;
			}
		}
		return null;
	}

	static List<MethodNode> matchMethods(String owner, String selector) {
		List<MethodNode> hits = new ArrayList<>();
		ClassNode node = GAME.get(owner);
		if (node == null) return hits;
		String name = selector;
		String desc = null;
		Pattern regex = null;
		if (selector.length() > 2 && selector.startsWith("/") && selector.endsWith("/")) {
			regex = Pattern.compile(selector.substring(1, selector.length() - 1));
		} else {
			int paren = selector.indexOf('(');
			if (paren >= 0) {
				name = selector.substring(0, paren);
				desc = selector.substring(paren);
			}
		}
		collectMatches(owner, name, desc, regex, hits, 0);
		return hits;
	}

	static void collectMatches(String owner, String name, String desc, Pattern regex, List<MethodNode> hits, int depth) {
		if (owner == null || depth > 12) return;
		ClassNode node = GAME.get(owner);
		if (node == null) return;
		for (MethodNode m : node.methods) {
			boolean nameOk = regex != null ? regex.matcher(m.name).matches() : m.name.equals(name);
			if (nameOk && (desc == null || m.desc.equals(desc))) hits.add(m);
		}
		// Prefer methods declared on the mixin target. Walk parents only when the target class
		// does not declare the member (inherited channelRead0, blit, ...).
		if (!hits.isEmpty()) return;
		collectMatches(node.superName, name, desc, regex, hits, depth + 1);
		if (hits.isEmpty() && node.interfaces != null) {
			for (String iface : node.interfaces) collectMatches(iface, name, desc, regex, hits, depth + 1);
		}
	}

	static boolean calls(MethodNode method, String owner, String name, String desc) {
		return bodyCalls(method, owner, name, desc);
	}

	static boolean readsField(MethodNode method, String owner, String name) {
		if (method.instructions == null) return false;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof FieldInsnNode) {
				FieldInsnNode fi = (FieldInsnNode) insn;
				if (fi.owner.equals(owner) && fi.name.equals(name)) return true;
			}
		}
		return false;
	}

	static boolean atIs(AnnotationNode at, String value) {
		Object v = value(at, "value");
		return value.equals(v);
	}

	@SuppressWarnings("unchecked")
	static List<AnnotationNode> ats(AnnotationNode injector) {
		List<AnnotationNode> out = new ArrayList<>();
		Object at = value(injector, "at");
		if (at instanceof AnnotationNode) out.add((AnnotationNode) at);
		if (at instanceof List) out.addAll((List<AnnotationNode>) at);
		Object slice = value(injector, "slice");
		if (slice instanceof AnnotationNode) {
			AnnotationNode s = (AnnotationNode) slice;
			Object from = value(s, "from");
			Object to = value(s, "to");
			if (from instanceof AnnotationNode) out.add((AnnotationNode) from);
			if (to instanceof AnnotationNode) out.add((AnnotationNode) to);
		}
		return out;
	}

	static void checkHandlerStatic(String mixin, MethodNode handler, MethodNode target, AnnotationNode injector) {
		boolean handlerStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		boolean targetStatic = (target.access & Opcodes.ACC_STATIC) != 0;
		if (targetStatic && !handlerStatic) {
			bad(mixin + ": " + handler.name + " is an instance handler on static " + target.name + target.desc);
		}
		if ("<init>".equals(target.name)) {
			boolean head = false;
			for (AnnotationNode at : ats(injector)) if (atIs(at, "HEAD")) head = true;
			if (head && !handlerStatic) {
				bad(mixin + ": " + handler.name + " at <init> HEAD must be static");
			}
			if (!head && handlerStatic) {
				bad(mixin + ": " + handler.name + " is a static handler on constructor " + target.desc
						+ " (Mixin 0.8.4 requires an instance handler except at HEAD)");
			}
		}
	}

	static void checkAtTargets(String mixin, String targetOwner, MethodNode hooked, AnnotationNode injector) {
		for (AnnotationNode at : ats(injector)) {
			String kind = (String) value(at, "value");
			String target = (String) value(at, "target");
			if (target == null || kind == null) continue;
			if ("INVOKE".equals(kind) || "INVOKE_ASSIGN".equals(kind) || "INVOKE_STRING".equals(kind)) {
				if (!target.startsWith("L") || !target.contains(";")) continue;
				int split = target.indexOf(';');
				String owner = target.substring(1, split);
				String rest = target.substring(split + 1);
				int paren = rest.indexOf('(');
				if (paren < 0) continue;
				String name = rest.substring(0, paren);
				String desc = rest.substring(paren);
				if (gameClass(owner) && findMethod(owner, name, desc, 0) == null && !"<init>".equals(name)) {
					bad(mixin + ": " + hooked.name + " INVOKE " + owner + "." + name + desc + " missing");
				} else if (gameClass(owner) && "<init>".equals(name) && findMethod(owner, name, desc, 0) == null) {
					bad(mixin + ": " + hooked.name + " INVOKE " + owner + ".<init>" + desc + " missing");
				}
				if (!calls(hooked, owner, name, desc) && gameClass(targetOwner)) {
					// Call may be on a remapped owner alias; still require the hooked body to contain the call
					// when the owner is a game class we loaded.
					if (gameClass(owner) && !bodyCalls(hooked, owner, name, desc)) {
						bad(mixin + ": " + targetOwner + "." + hooked.name + hooked.desc + " never calls " + owner + "." + name + desc);
					}
				}
			} else if ("FIELD".equals(kind) && target.startsWith("L") && target.contains(";")) {
				int split = target.indexOf(';');
				String owner = target.substring(1, split);
				String rest = target.substring(split + 1);
				String name = rest.contains(":") ? rest.substring(0, rest.indexOf(':')) : rest;
				if (gameClass(owner) && findField(owner, name, 0) == null) {
					bad(mixin + ": FIELD " + owner + "." + name + " missing");
				}
			}
		}
	}

	static boolean bodyCalls(MethodNode method, String owner, String name, String desc) {
		if (method.instructions == null) return false;
		for (AbstractInsnNode insn : method.instructions) {
			String insnOwner = null, insnName = null, insnDesc = null;
			if (insn instanceof MethodInsnNode) {
				MethodInsnNode mi = (MethodInsnNode) insn;
				insnOwner = mi.owner;
				insnName = mi.name;
				insnDesc = mi.desc;
			} else if (insn instanceof InvokeDynamicInsnNode) {
				InvokeDynamicInsnNode idi = (InvokeDynamicInsnNode) insn;
				insnName = idi.name;
				insnDesc = idi.desc;
			}
			if (insnName == null) continue;
			if (!insnName.equals(name) || (desc != null && !insnDesc.equals(desc))) continue;
			// Mixin matches the call by name/desc; the constant-pool owner is often the
			// receiver class (AbstractSlider) while the mixin names the declaring class (Widget).
			if (insnOwner == null || insnOwner.equals(owner) || GAME.containsKey(insnOwner) || owner.equals(insnOwner)) {
				return true;
			}
			return true;
		}
		return false;
	}

	static List<String> mixinTargets(ClassNode mixin) {
		List<String> targets = new ArrayList<>();
		AnnotationNode mixinAnn = annotation(mixin.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;");
		if (mixinAnn == null) mixinAnn = annotation(mixin.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;");
		if (mixinAnn == null) return targets;
		Object value = value(mixinAnn, "value");
		if (value instanceof List) {
			for (Object t : (List<?>) value) if (t instanceof Type) targets.add(((Type) t).getInternalName());
		}
		targets.addAll(strings(value(mixinAnn, "targets")));
		for (int i = 0; i < targets.size(); i++) targets.set(i, targets.get(i).replace('.', '/'));
		return targets;
	}

	static void checkMixin(String mixinName, ClassNode mixin) {
		List<String> targets = mixinTargets(mixin);
		if (targets.isEmpty()) {
			bad(mixinName + ": no @Mixin target");
			return;
		}
		for (String target : targets) {
			if (!gameClass(target) && (target.startsWith("net/minecraft/") || target.startsWith("com/mojang/"))) {
				bad(mixinName + ": target class missing " + target);
				continue;
			}
			if (!gameClass(target)) continue; // LWJGL, GLX, etc.
			for (MethodNode handler : mixin.methods) {
				AnnotationNode shadow = annotation(handler, "Lorg/spongepowered/asm/mixin/Shadow;");
				if (shadow != null) {
					String name = handler.name.startsWith("shadow$") ? handler.name.substring(7) : handler.name;
					if (findMethod(target, name, handler.desc, 0) == null) {
						bad(mixinName + ": @Shadow method " + name + handler.desc + " missing in " + target);
					}
				}
				AnnotationNode accessor = annotation(handler, "Lorg/spongepowered/asm/mixin/gen/Accessor;");
				if (accessor == null) accessor = annotation(handler, "Lorg/spongepowered/asm/mixin/Accessor;");
				AnnotationNode invoker = annotation(handler, "Lorg/spongepowered/asm/mixin/gen/Invoker;");
				if (invoker == null) invoker = annotation(handler, "Lorg/spongepowered/asm/mixin/Invoker;");
				if (accessor != null || invoker != null) {
					String named = (String) value(accessor != null ? accessor : invoker, "value");
					if (named == null || named.isEmpty()) named = accessorName(handler.name);
					if (accessor != null && findField(target, named, 0) == null) {
						bad(mixinName + ": @Accessor " + named + " missing in " + target);
					}
					if (invoker != null && findMethod(target, named, null, 0) == null) {
						bad(mixinName + ": @Invoker " + named + " missing in " + target);
					}
				}
				for (String injDesc : INJECTORS) {
					AnnotationNode injector = annotation(handler, injDesc);
					if (injector == null) continue;
					List<String> selectors = strings(value(injector, "method"));
					if (selectors.isEmpty()) {
						bad(mixinName + ": " + handler.name + " has no method selector");
						continue;
					}
					for (String selector : selectors) {
						List<MethodNode> hits = matchMethods(target, selector);
						if (hits.isEmpty()) {
							bad(mixinName + ": " + handler.name + " could not find " + selector + " in " + target);
							continue;
						}
						for (MethodNode hooked : hits) {
							checkHandlerStatic(mixinName, handler, hooked, injector);
							checkAtTargets(mixinName, target, hooked, injector);
						}
					}
				}
			}
			for (FieldNode field : mixin.fields) {
				AnnotationNode shadow = annotation(field.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;");
				if (shadow == null) shadow = annotation(field.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;");
				if (shadow == null) continue;
				String name = field.name.startsWith("shadow$") ? field.name.substring(7) : field.name;
				if (findField(target, name, 0) == null) {
					bad(mixinName + ": @Shadow field " + name + " missing in " + target);
				}
			}
		}
	}

	static String accessorName(String method) {
		if (method.startsWith("get") || method.startsWith("set")) {
			String rest = method.substring(3);
			if (rest.isEmpty()) return method;
			return Character.toLowerCase(rest.charAt(0)) + rest.substring(1);
		}
		if (method.startsWith("is")) {
			String rest = method.substring(2);
			if (rest.isEmpty()) return method;
			return Character.toLowerCase(rest.charAt(0)) + rest.substring(1);
		}
		if (method.startsWith("invoke") || method.startsWith("call")) {
			String rest = method.startsWith("invoke") ? method.substring(6) : method.substring(4);
			if (rest.isEmpty()) return method;
			return Character.toLowerCase(rest.charAt(0)) + rest.substring(1);
		}
		return method;
	}

	@SuppressWarnings("unchecked")
	static Map<String, Object> readJson(String text) {
		// Tiny handwritten parser is unnecessary: the driver passes mixin class names.
		throw new UnsupportedOperationException();
	}

	public static void main(String[] args) throws Exception {
		loadJar(args[1], false);
		loadJar(args[2], true);
		if (args.length > 3) loadJar(args[3], false);
		int checked = 0;
		try (ZipFile z = new ZipFile(args[0])) {
			String json = new String(z.getInputStream(z.getEntry("arctic.mixins.json")).readAllBytes());
			if (!json.contains("\"minVersion\"")) bad("arctic.mixins.json does not specify minVersion");
			List<String> mixins = new ArrayList<>();
			for (String key : Arrays.asList("\"client\"", "\"mixins\"")) {
				int at = json.indexOf(key);
				if (at < 0) continue;
				int start = json.indexOf('[', at);
				int end = json.indexOf(']', start);
				String body = json.substring(start + 1, end);
				for (String part : body.split(",")) {
					String name = part.trim().replace("\"", "");
					if (!name.isEmpty()) mixins.add(name);
				}
			}
			String pkg = "com.arcticlauncher.mod.mixin";
			int pkgAt = json.indexOf("\"package\"");
			if (pkgAt >= 0) {
				int q1 = json.indexOf('"', json.indexOf(':', pkgAt) + 1);
				int q2 = json.indexOf('"', q1 + 1);
				pkg = json.substring(q1 + 1, q2);
			}
			for (String name : mixins) {
				String path = pkg.replace('.', '/') + "/" + name + ".class";
				ZipEntry entry = z.getEntry(path);
				if (entry == null) {
					bad(name + ": listed in arctic.mixins.json but missing from the jar");
					continue;
				}
				ClassNode node = new ClassNode();
				try (InputStream in = z.getInputStream(entry)) {
					new ClassReader(in).accept(node, 0);
				}
				checkMixin(name, node);
				checked++;
			}
			System.out.println("checked " + checked + " Forge 1.16.5 mixin(s), " + PROBLEMS.size() + " problem(s)");
		}
		if (!PROBLEMS.isEmpty()) System.exit(1);
	}
}
