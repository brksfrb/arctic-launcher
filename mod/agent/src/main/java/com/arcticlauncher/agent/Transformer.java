package com.arcticlauncher.agent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Finds the hook points by what classes and methods look like, never by Minecraft version or
 * mapping names, so one agent serves every version and loader:
 *
 * <ul>
 * <li>authlib 1.5-5 (Minecraft 1.8.9-1.20.1): the session service's
 * {@code getTextures(GameProfile, boolean)} map gets Arctic's skin and cape.</li>
 * <li>authlib 6+ (1.20.2-26.x, including authlib 10's {@code MinecraftServicesSessionService}):
 * {@code getPackedTextures(GameProfile)} and {@code unpackTextures(Property)}.</li>
 * <li>1.13+ icon: where a {@code GameProfile}'s name goes straight into chat text
 * ({@code Component.literal}, {@code new TextComponent}), the name is asked from the agent.</li>
 * <li>1.8.9-1.12.2 icon: the font renderer (the class naming {@code unicode_page_} textures):
 * its public draw and width methods for strings. Methods that draw typed text through it (text
 * fields draw a {@code "_"} cursor, signs mark the edited line {@code "> line <"}) tell the agent
 * while they run, so what is typed never gets the icon.</li>
 * </ul>
 *
 * Login, {@code joinServer}, {@code hasJoinedServer}, profile keys and chat signing are in other
 * methods, which are never changed. Anything unexpected leaves the class as it was.
 */
final class Transformer implements ClassFileTransformer {
	static final String GAME_PROFILE = "com/mojang/authlib/GameProfile";
	static final String PROPERTY = "com/mojang/authlib/properties/Property";
	static final String GET_TEXTURES = "(L" + GAME_PROFILE + ";Z)Ljava/util/Map;";
	static final String GET_PACKED = "(L" + GAME_PROFILE + ";)L" + PROPERTY + ";";
	static final String UNPACK = "(L" + PROPERTY + ";)Lcom/mojang/authlib/minecraft/MinecraftProfileTextures;";
	static final String DRAW = "(Ljava/lang/String;FFIZ)I";
	static final String WIDTH = "(Ljava/lang/String;)I";

	private static final byte[] PROFILE_BYTES = ascii(GAME_PROFILE);
	private static final byte[] FONT_BYTES = ascii("textures/font/unicode_page_");
	/** Constant pool entries (tag 1, length, bytes) of the strings typed-text drawing has. */
	private static final String CURSOR = "_";
	private static final String SIGN_EDIT = "> ";
	private static final byte[] CURSOR_BYTES = {1, 0, 1, '_'};
	private static final byte[] SIGN_EDIT_BYTES = {1, 0, 2, '>', ' '};
	/** The 1.8.9-1.12.2 font renderer, once hooked; null before and on 1.13+. */
	private volatile String fontClass;
	private final Set<String> said = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

	@Override
	public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
		if (name == null || bytes == null || redefined != null) {
			return null;
		}
		try {
			String foreign = Agent.Skip.forClass(name);
			if (foreign != null) {
				Agent.stop(foreign);
				return null;
			}
			if (!Agent.active()) {
				return null;
			}
			if (name.startsWith("com/mojang/authlib/")) {
				return authlib(name, bytes);
			}
			if (name.indexOf('/') < 0 || name.startsWith("net/minecraft/")) {
				boolean profile = contains(bytes, PROFILE_BYTES);
				boolean font = contains(bytes, FONT_BYTES);
				boolean typed = fontClass != null && !name.equals(fontClass)
						&& (contains(bytes, CURSOR_BYTES) || contains(bytes, SIGN_EDIT_BYTES));
				if (profile || font || typed) {
					return game(name, bytes, profile, font, typed);
				}
			}
		} catch (Throwable t) {
			once("left " + name + " unchanged: " + t);
		}
		return null;
	}

	/** The texture lookups of authlib's session service; null if this class has none. */
	byte[] authlib(String name, byte[] bytes) {
		ClassNode cn = read(bytes);
		if ((cn.access & (Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT)) != 0) {
			return null;
		}
		StringBuilder hooked = new StringBuilder();
		for (MethodNode m : cn.methods) {
			if ((m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE)) != 0) {
				continue;
			}
			if (m.name.equals("getTextures") && m.desc.equals(GET_TEXTURES)) {
				filterReturns(m, Hooks.TEXTURES, "java/util/Map");
				hooked.append(" getTextures(GameProfile, boolean)");
			} else if (m.name.equals("getPackedTextures") && m.desc.equals(GET_PACKED)) {
				filterReturns(m, Hooks.PACKED, PROPERTY);
				hooked.append(" getPackedTextures(GameProfile)");
			} else if (m.name.equals("unpackTextures") && m.desc.equals(UNPACK)) {
				filterReturns(m, Hooks.UNPACK, "com/mojang/authlib/minecraft/MinecraftProfileTextures");
				hooked.append(" unpackTextures(Property)");
			}
		}
		if (hooked.length() == 0) {
			if (name.endsWith("MinecraftSessionService") && !name.endsWith("/MinecraftSessionService")
					&& !name.contains("Http") || name.endsWith("ServicesSessionService")) {
				once("skins: no texture lookup known in " + name + "; skins and capes stay as they are");
			}
			return null;
		}
		Log.info("skins: " + name.replace('/', '.') + ":" + hooked);
		return write(cn);
	}

	/** Font renderer and typed text (1.8.9-1.12.2), name → chat text call sites (1.13+). */
	byte[] game(String name, byte[] bytes, boolean profile, boolean font, boolean typed) {
		ClassNode cn = read(bytes);
		boolean changed = false;
		if (font) {
			int n = 0;
			for (MethodNode m : cn.methods) {
				if ((m.access & Opcodes.ACC_PUBLIC) != 0 && (m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) == 0
						&& (m.desc.equals(DRAW) || m.desc.equals(WIDTH))) {
					m.instructions.insert(textFilter());
					n++;
				}
			}
			if (n > 0) {
				changed = true;
				fontClass = name;
				Hooks.oldFontHooked = true;
				Log.info("icon: font renderer " + name + " (" + n + " methods)");
			}
		}
		String font189 = fontClass;
		if (typed && font189 != null) {
			for (MethodNode m : cn.methods) {
				if (drawsTyped(m, font189)) {
					markEditing(m);
					changed = true;
					once("icon: no icon in typed text drawn by " + name + "." + m.name);
				}
			}
		}
		// LDC of a class needs class files from Java 5 on; 1.13+ is Java 8.
		if (profile && (cn.version & 0xffff) >= Opcodes.V1_5) {
			for (MethodNode m : cn.methods) {
				for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
					if (!isProfileName(insn)) {
						continue;
					}
					String target = textTarget(next(insn));
					if (target == null) {
						continue;
					}
					InsnList call = nameCall(target);
					AbstractInsnNode last = call.getLast();
					m.instructions.insert(insn, call);
					m.instructions.remove(insn);
					insn = last;
					changed = true;
					once("icon: " + name + "." + m.name + " (names into " + target + ")");
				}
			}
		}
		return changed ? write(cn) : null;
	}

	/** Whether a method draws or measures text with the font renderer and has a typing marker ({@code "_"}, {@code "> "}). */
	static boolean drawsTyped(MethodNode m, String font) {
		if ((m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
			return false;
		}
		boolean marker = false;
		boolean drawn = false;
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof LdcInsnNode) {
				Object c = ((LdcInsnNode) insn).cst;
				marker |= CURSOR.equals(c) || SIGN_EDIT.equals(c);
			} else if (insn.getOpcode() == Opcodes.INVOKEVIRTUAL) {
				MethodInsnNode call = (MethodInsnNode) insn;
				drawn |= call.owner.equals(font) && call.desc.startsWith("(Ljava/lang/String;") && call.desc.endsWith(")I");
			}
		}
		return marker && drawn;
	}

	/** hook.apply(TRUE) at the start, hook.apply(FALSE) before every return (no new branches or locals). */
	static void markEditing(MethodNode m) {
		m.instructions.insert(editingCall(true));
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			int op = insn.getOpcode();
			if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) {
				m.instructions.insertBefore(insn, editingCall(false));
			}
		}
	}

	private static InsnList editingCall(boolean start) {
		InsnList call = new InsnList();
		hook(call, Hooks.EDITING, "java/util/function/Function");
		call.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/lang/Boolean", start ? "TRUE" : "FALSE", "Ljava/lang/Boolean;"));
		call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/Function", "apply",
				"(Ljava/lang/Object;)Ljava/lang/Object;", true));
		call.add(new InsnNode(Opcodes.POP));
		return call;
	}

	static boolean isProfileName(AbstractInsnNode insn) {
		if (insn.getOpcode() != Opcodes.INVOKEVIRTUAL) {
			return false;
		}
		MethodInsnNode m = (MethodInsnNode) insn;
		return m.owner.equals(GAME_PROFILE) && (m.name.equals("getName") || m.name.equals("name"))
				&& m.desc.equals("()Ljava/lang/String;");
	}

	/**
	 * The class a name is made into when this instruction takes the name as its only argument and
	 * makes chat text of it: a static interface method returning an object ({@code Component.literal},
	 * 1.19+) or a game class's {@code <init>(String)} ({@code new TextComponent}, 1.13-1.18). Which
	 * of those really is text is decided when it runs ({@link Hooks#isTextClass}). Null otherwise.
	 */
	static String textTarget(AbstractInsnNode next) {
		if (!(next instanceof MethodInsnNode)) {
			return null;
		}
		MethodInsnNode m = (MethodInsnNode) next;
		if (!gameClass(m.owner) || !m.desc.startsWith("(Ljava/lang/String;)")) {
			return null;
		}
		if (m.getOpcode() == Opcodes.INVOKESTATIC && m.itf && m.desc.endsWith(";") && !m.desc.endsWith(")Ljava/lang/String;")) {
			return m.owner;
		}
		if (m.getOpcode() == Opcodes.INVOKESPECIAL && m.name.equals("<init>") && m.desc.equals("(Ljava/lang/String;)V")) {
			return m.owner;
		}
		return null;
	}

	private static boolean gameClass(String name) {
		return name.indexOf('/') < 0 || name.startsWith("net/minecraft/");
	}

	private static AbstractInsnNode next(AbstractInsnNode insn) {
		AbstractInsnNode n = insn.getNext();
		while (n != null && n.getOpcode() < 0) {
			n = n.getNext();
		}
		return n;
	}

	/** Before every {@code ARETURN}: result = hook.apply(result, first argument). */
	static void filterReturns(MethodNode m, String key, String type) {
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() != Opcodes.ARETURN) {
				continue;
			}
			InsnList call = new InsnList();
			hook(call, key, "java/util/function/BiFunction");
			call.add(new InsnNode(Opcodes.SWAP));
			call.add(new VarInsnNode(Opcodes.ALOAD, 1));
			call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/BiFunction", "apply",
					"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true));
			call.add(new TypeInsnNode(Opcodes.CHECKCAST, type));
			m.instructions.insertBefore(insn, call);
		}
	}

	/** profile → hook.apply(profile, TargetClass.class), in place of {@code profile.getName()}. */
	static InsnList nameCall(String target) {
		InsnList call = new InsnList();
		call.add(new LdcInsnNode(Type.getObjectType(target)));
		hook(call, Hooks.NAME, "java/util/function/BiFunction");
		call.add(new InsnNode(Opcodes.DUP_X2));
		call.add(new InsnNode(Opcodes.POP));
		call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/BiFunction", "apply",
				"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true));
		call.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/String"));
		return call;
	}

	/** At a method's start: text = hook.apply(text). */
	static InsnList textFilter() {
		InsnList call = new InsnList();
		hook(call, Hooks.TEXT, "java/util/function/Function");
		call.add(new VarInsnNode(Opcodes.ALOAD, 1));
		call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/Function", "apply",
				"(Ljava/lang/Object;)Ljava/lang/Object;", true));
		call.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/String"));
		call.add(new VarInsnNode(Opcodes.ASTORE, 1));
		return call;
	}

	/** Pushes the hook object: {@code (type) System.getProperties().get(key)}. */
	private static void hook(InsnList call, String key, String type) {
		call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/System", "getProperties", "()Ljava/util/Properties;", false));
		call.add(new LdcInsnNode(key));
		call.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/util/Properties", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", false));
		call.add(new TypeInsnNode(Opcodes.CHECKCAST, type));
	}

	private static ClassNode read(byte[] bytes) {
		ClassNode cn = new ClassNode();
		new ClassReader(bytes).accept(cn, 0);
		return cn;
	}

	/** Stack sizes worked out again; frames stay as they were (no new branches, no new locals). */
	private static byte[] write(ClassNode cn) {
		ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cn.accept(w);
		return w.toByteArray();
	}

	private void once(String line) {
		if (said.size() < 200 && said.add(line)) {
			Log.info(line);
		}
	}

	static boolean contains(byte[] haystack, byte[] needle) {
		outer:
		for (int i = 0, end = haystack.length - needle.length; i <= end; i++) {
			for (int j = 0; j < needle.length; j++) {
				if (haystack[i + j] != needle[j]) {
					continue outer;
				}
			}
			return true;
		}
		return false;
	}

	private static byte[] ascii(String s) {
		byte[] out = new byte[s.length()];
		for (int i = 0; i < s.length(); i++) {
			out[i] = (byte) s.charAt(i);
		}
		return out;
	}
}
