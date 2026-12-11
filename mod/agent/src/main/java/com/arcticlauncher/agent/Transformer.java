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
import org.objectweb.asm.tree.FieldNode;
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
 * <li>1.13+ badge: where a {@code GameProfile}'s name goes straight into chat text
 * ({@code Component.literal}, {@code new TextComponent}), the name is asked from the agent (player
 * list size when the method has parameters, like {@code getNameForDisplay(PlayerInfo)}; name tag
 * size for {@code Player.getName()}). The badge is a glyph of the default font: the vanilla resource
 * pack (the class naming {@code .mcassetsroot}, or 1.19.3+ the class its builder makes with a list
 * and a map) gives out a {@code font/default.json} with the badge providers and the badge textures
 * ({@link BadgeFont}). 1.13-1.15 fonts (naming {@code ArabicShapingException}, drawing
 * {@code (String, float, float, int)}) filter their strings so the name keeps its colour.</li>
 * <li>1.8.9-1.12.2 badge: the font renderer (the class naming {@code unicode_page_} textures): its
 * public draw and width methods for strings draw the badge picture and make room for it
 * ({@link LegacyBadge}). Methods that draw typed text through it (text fields draw a {@code "_"}
 * cursor, signs mark the edited line {@code "> line <"}) tell the agent while they run, so what is
 * typed never gets the badge.</li>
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
	/** 1.8.9-1.12.2 {@code drawSplitString(text, x, y, wrapWidth, colour)}, {@code listFormattedStringToWidth(text, width)}, {@code splitStringWidth(text, width)}. */
	static final String SPLIT_DRAW = "(Ljava/lang/String;IIII)V";
	static final String SPLIT_LIST = "(Ljava/lang/String;I)Ljava/util/List;";
	static final String SPLIT_HEIGHT = "(Ljava/lang/String;I)I";

	private static final byte[] PROFILE_BYTES = ascii(GAME_PROFILE);
	private static final byte[] FONT_BYTES = ascii("textures/font/unicode_page_");
	private static final byte[] ASSETS_ROOT_BYTES = ascii(".mcassetsroot");
	/** Names the 1.16+ string decomposer calls ({@code Character.isHighSurrogate} and friends). */
	private static final byte[] HIGH_SURROGATE_BYTES = ascii("isHighSurrogate");
	private static final byte[] LOW_SURROGATE_BYTES = ascii("isLowSurrogate");
	private static final byte[] TO_CODE_POINT_BYTES = ascii("toCodePoint");
	/** {@code sipush 167} ('§') and {@code bipush 127} in code: what the game's "may this character be typed" method compares with. */
	private static final byte[] SIPUSH_SECTION = {0x11, 0, (byte) 167};
	private static final byte[] BIPUSH_DEL = {0x10, 127};
	private static final byte[] FLAT_FONT_BYTES = ascii("com/ibm/icu/text/ArabicShapingException");
	static final String FLAT_DRAW = "(Ljava/lang/String;FFI)I";
	/** Constant pool entries (tag 1, length, bytes) of the strings typed-text drawing has. */
	private static final String CURSOR = "_";
	private static final String SIGN_EDIT = "> ";
	private static final byte[] CURSOR_BYTES = {1, 0, 1, '_'};
	private static final byte[] SIGN_EDIT_BYTES = {1, 0, 2, '>', ' '};
	/** The 1.8.9-1.12.2 font renderer, once hooked; null before and on 1.13+. */
	private volatile String fontClass;
	private final Set<String> said = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
	/** 1.19.3+ vanilla resource pack classes, seen made by the pack builder before they load. */
	private final Set<String> vanillaPacks = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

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
			if (!Agent.active() || !Hooks.present()) {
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
				boolean pack = vanillaPacks.contains(name) || contains(bytes, ASSETS_ROOT_BYTES);
				boolean flat = !font && contains(bytes, FLAT_FONT_BYTES);
				boolean decomposer = !font && !flat && contains(bytes, HIGH_SURROGATE_BYTES) && contains(bytes, LOW_SURROGATE_BYTES)
						&& contains(bytes, TO_CODE_POINT_BYTES);
				boolean input = !font && contains(bytes, SIPUSH_SECTION) && contains(bytes, BIPUSH_DEL);
				if (profile || font || typed || pack || flat || decomposer || input) {
					return game(name, bytes, profile, font, typed, pack, flat, decomposer, input);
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

	byte[] game(String name, byte[] bytes, boolean profile, boolean font, boolean typed) {
		return game(name, bytes, profile, font, typed, false, false);
	}

	/** Font renderer and typed text (1.8.9-1.12.2), name → chat text call sites, vanilla pack and flat font (1.13+). */
	byte[] game(String name, byte[] bytes, boolean profile, boolean font, boolean typed, boolean pack, boolean flat) {
		return game(name, bytes, profile, font, typed, pack, flat, false);
	}

	byte[] game(String name, byte[] bytes, boolean profile, boolean font, boolean typed, boolean pack, boolean flat,
			boolean decomposer) {
		return game(name, bytes, profile, font, typed, pack, flat, decomposer, false);
	}

	byte[] game(String name, byte[] bytes, boolean profile, boolean font, boolean typed, boolean pack, boolean flat,
			boolean decomposer, boolean input) {
		ClassNode cn = read(bytes);
		boolean changed = false;
		if (input) {
			changed |= inputFilter(name, cn);
		}
		if (decomposer) {
			changed |= decomposer(name, cn);
		}
		if (profile) {
			changed |= displayName(name, cn);
		}
		if (pack) {
			changed |= pack(name, cn);
		}
		if (flat) {
			changed |= flatFont(name, cn);
		}
		if (font) {
			int n = 0;
			for (MethodNode m : cn.methods) {
				if ((m.access & Opcodes.ACC_PUBLIC) == 0 || (m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) {
					continue;
				}
				if (m.desc.equals(DRAW)) {
					InsnList entry = textFilter();
					entry.add(drawCall());
					m.instructions.insert(entry);
					n++;
				} else if (m.desc.equals(WIDTH)) {
					m.instructions.insert(textFilter());
					widthReturns(m);
					n++;
				} else if (m.desc.equals(SPLIT_DRAW) || m.desc.equals(SPLIT_LIST) || m.desc.equals(SPLIT_HEIGHT)) {
					// drawSplitString and the wrapping draw through private paths that have no badge: names
					// inside them are neither measured with room for one nor drawn with it.
					markEditing(m);
					n++;
				}
			}
			if (n > 0) {
				changed = true;
				fontClass = name;
				Hooks.oldFontHooked = true;
				Log.info("badge: font renderer " + name + " (" + n + " methods)");
			}
		}
		String font189 = fontClass;
		if (typed && font189 != null) {
			for (MethodNode m : cn.methods) {
				if (drawsTyped(m, font189)) {
					markEditing(m);
					changed = true;
					once("badge: none in typed text drawn by " + name + "." + m.name);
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
					int site = site(m, insn);
					if (site == SITE_OTHER) {
						once("badge: none in " + name + "." + m.name + " (a name made into text, not a player list row or name tag)");
						continue;
					}
					boolean tab = site == SITE_TAB;
					InsnList call = nameCall(target, tab);
					AbstractInsnNode last = call.getLast();
					m.instructions.insert(insn, call);
					m.instructions.remove(insn);
					insn = last;
					changed = true;
					once("badge: " + name + "." + m.name + " (names into " + target + (tab ? ", player list size)" : ", name tag size)"));
				}
			}
		}
		return changed ? write(cn) : null;
	}

	static final int SITE_TAG = 0;
	static final int SITE_TAB = 1;
	static final int SITE_OTHER = 2;

	/**
	 * Which size a name made into text at {@code getName} gets: the player list row ({@code
	 * getNameForDisplay(PlayerInfo)}: the profile comes from {@code getProfile()} of a parameter
	 * of the method), the name tag ({@code Player.getName()}: no parameters), or none (other
	 * places that make a name into text, e.g. the spectator menu: left plain).
	 */
	static int site(MethodNode m, AbstractInsnNode getName) {
		if (m.desc.startsWith("()")) {
			return SITE_TAG;
		}
		AbstractInsnNode prev = getName.getPrevious();
		while (prev != null && prev.getOpcode() < 0) {
			prev = prev.getPrevious();
		}
		if (prev instanceof MethodInsnNode && (prev.getOpcode() == Opcodes.INVOKEVIRTUAL || prev.getOpcode() == Opcodes.INVOKEINTERFACE)) {
			MethodInsnNode get = (MethodInsnNode) prev;
			if (get.desc.equals("()L" + GAME_PROFILE + ";")) {
				for (Type arg : Type.getArgumentTypes(m.desc)) {
					if (arg.getSort() == Type.OBJECT && arg.getInternalName().equals(get.owner)) {
						return SITE_TAB;
					}
				}
			}
		}
		return SITE_OTHER;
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
		filterReturns(m, key, type, 1);
	}

	/** Before every {@code ARETURN}: result = hook.apply(result, argument in local {@code arg}, or null when {@code arg < 0}). */
	static void filterReturns(MethodNode m, String key, String type, int arg) {
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() != Opcodes.ARETURN) {
				continue;
			}
			InsnList call = new InsnList();
			hook(call, key, "java/util/function/BiFunction");
			call.add(new InsnNode(Opcodes.SWAP));
			call.add(arg < 0 ? new InsnNode(Opcodes.ACONST_NULL) : new VarInsnNode(Opcodes.ALOAD, arg));
			call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/BiFunction", "apply",
					"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true));
			call.add(new TypeInsnNode(Opcodes.CHECKCAST, type));
			m.instructions.insertBefore(insn, call);
		}
	}

	/** profile → hook.apply(profile, TargetClass.class), in place of {@code profile.getName()}. */
	static InsnList nameCall(String target, boolean tab) {
		InsnList call = new InsnList();
		call.add(new LdcInsnNode(Type.getObjectType(target)));
		hook(call, tab ? Hooks.NAME_TAB : Hooks.NAME, "java/util/function/BiFunction");
		call.add(new InsnNode(Opcodes.DUP_X2));
		call.add(new InsnNode(Opcodes.POP));
		call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/BiFunction", "apply",
				"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true));
		call.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/String"));
		return call;
	}

	/**
	 * The vanilla resource pack. 1.13-1.19.2 (the class naming {@code .mcassetsroot} itself): its
	 * {@code (PackType, ResourceLocation)} methods returning a stream or whether it has the resource.
	 * 1.19.3+ (that class is the builder): the class it makes with a list and a map is remembered;
	 * once it loads, its {@code (PackType, ResourceLocation)} supplier and its
	 * {@code (PackType, String, String, output)} listing.
	 */
	boolean pack(String name, ClassNode cn) {
		boolean made = vanillaPacks.contains(name);
		StringBuilder hooked = new StringBuilder();
		for (MethodNode m : cn.methods) {
			if ((m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
				continue;
			}
			Type[] args = Type.getArgumentTypes(m.desc);
			Type ret = Type.getReturnType(m.desc);
			if (args.length == 2 && gameType(args[0]) && gameType(args[1])) {
				// Obfuscated frames mark dead arguments unusable: the location is noted at the start
				// (where every argument is live) and the returns read it back.
				if (ret.getDescriptor().equals("Ljava/io/InputStream;")) {
					filterReturns(m, Hooks.PACK_STREAM, "java/io/InputStream", -1);
					m.instructions.insert(noteLocation());
					hooked.append(" stream");
				} else if (ret == Type.BOOLEAN_TYPE) {
					hasReturns(m);
					m.instructions.insert(noteLocation());
					hooked.append(" has");
				} else if (made && (m.access & Opcodes.ACC_PUBLIC) != 0 && gameType(ret) && !ret.equals(args[0]) && !ret.equals(args[1])) {
					filterReturns(m, Hooks.PACK_SUPPLIER, ret.getInternalName(), -1);
					m.instructions.insert(noteLocation());
					hooked.append(" supplier");
				}
			} else if (made && (m.access & Opcodes.ACC_PUBLIC) != 0 && args.length == 4 && ret == Type.VOID_TYPE && gameType(args[0])
					&& args[1].getDescriptor().equals("Ljava/lang/String;") && args[2].getDescriptor().equals("Ljava/lang/String;")
					&& gameType(args[3])) {
				InsnList call = new InsnList();
				hook(call, Hooks.PACK_LIST, "java/util/function/BiFunction");
				call.add(new VarInsnNode(Opcodes.ALOAD, 4));
				call.add(new VarInsnNode(Opcodes.ALOAD, 3));
				call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/BiFunction", "apply",
						"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true));
				call.add(new TypeInsnNode(Opcodes.CHECKCAST, args[3].getInternalName()));
				call.add(new VarInsnNode(Opcodes.ASTORE, 4));
				m.instructions.insert(call);
				hooked.append(" listing");
			}
		}
		if (hooked.length() > 0) {
			Hooks.packHooked = true;
			Log.info("badge: vanilla resources " + name + ":" + hooked);
			return true;
		}
		// The 1.19.3+ builder: what it makes with a list and a map is the pack.
		for (MethodNode m : cn.methods) {
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn.getOpcode() != Opcodes.INVOKESPECIAL) {
					continue;
				}
				MethodInsnNode call = (MethodInsnNode) insn;
				if (call.name.equals("<init>") && gameClass(call.owner) && !call.owner.equals(name)
						&& call.desc.contains("Ljava/util/List;") && call.desc.contains("Ljava/util/Map;")
						&& vanillaPacks.size() < 8 && vanillaPacks.add(call.owner)) {
					Log.info("badge: vanilla resources are " + call.owner + " (made by " + name + ")");
				}
			}
		}
		return false;
	}

	/** At a pack method's start: hook.apply(location), noted for its returns. */
	private static InsnList noteLocation() {
		InsnList call = new InsnList();
		hook(call, Hooks.PACK_AT, "java/util/function/Function");
		call.add(new VarInsnNode(Opcodes.ALOAD, 2));
		call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/Function", "apply",
				"(Ljava/lang/Object;)Ljava/lang/Object;", true));
		call.add(new InsnNode(Opcodes.POP));
		return call;
	}

	private static boolean gameType(Type t) {
		return t.getSort() == Type.OBJECT && gameClass(t.getInternalName());
	}

	/** Before every {@code IRETURN} of a boolean method: result = hook.apply(Boolean, second argument). */
	private static void hasReturns(MethodNode m) {
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() != Opcodes.IRETURN) {
				continue;
			}
			InsnList call = new InsnList();
			call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false));
			hook(call, Hooks.PACK_HAS, "java/util/function/BiFunction");
			call.add(new InsnNode(Opcodes.SWAP));
			call.add(new InsnNode(Opcodes.ACONST_NULL));
			call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/BiFunction", "apply",
					"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true));
			call.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/Boolean"));
			call.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false));
			m.instructions.insertBefore(insn, call);
		}
	}

	/**
	 * 1.16+: the class every string the font draws or measures goes through ({@code StringDecomposer}:
	 * only static methods {@code (String, ..., sink)boolean}, two or more of them with the same
	 * game-class sink last). Their text is asked for the badge characters nobody but the agent may
	 * add ({@link Hooks#clean}), so chat, signs, books, anvil names and the rest can't fake a badge.
	 */
	boolean decomposer(String name, ClassNode cn) {
		if ((cn.access & Opcodes.ACC_INTERFACE) != 0) {
			return false;
		}
		java.util.Map<String, Integer> sinks = new java.util.HashMap<String, Integer>();
		for (MethodNode m : cn.methods) {
			if (m.name.equals("<init>") || m.name.equals("<clinit>")) {
				continue;
			}
			if ((m.access & Opcodes.ACC_STATIC) == 0) {
				return false;
			}
			if (isDecomposing(m, name)) {
				String sink = Type.getArgumentTypes(m.desc)[Type.getArgumentTypes(m.desc).length - 1].getInternalName();
				Integer n = sinks.get(sink);
				sinks.put(sink, n == null ? 1 : n + 1);
			}
		}
		// The sink most methods take (ties: the smaller name), never the HashMap's order.
		String sink = null;
		int most = 1;
		for (java.util.Map.Entry<String, Integer> e : sinks.entrySet()) {
			if (e.getValue() > most || e.getValue() == most && sink != null && e.getKey().compareTo(sink) < 0) {
				sink = e.getKey();
				most = e.getValue();
			}
		}
		if (sink == null) {
			return false;
		}
		int n = 0;
		for (MethodNode m : cn.methods) {
			if (isDecomposing(m, name) && parsesCodes(m)
					&& Type.getArgumentTypes(m.desc)[Type.getArgumentTypes(m.desc).length - 1].getInternalName().equals(sink)) {
				m.instructions.insert(textFilter(Hooks.CLEAN_SAME, 0));
				n++;
			}
		}
		Log.info("badge: string decomposer " + name + " (" + n + " methods): badge characters in other text are dropped");
		return n > 0;
	}

	/**
	 * The game's "may this character be typed" method ({@code SharedConstants.isAllowedChatCharacter},
	 * 1.8.9-1.12.2 {@code ChatAllowedCharacters.isAllowedCharacter}): a public static {@code (char)boolean}
	 * or {@code (int)boolean} that compares with {@code §} (167) and DEL (127). Text fields, signs,
	 * books and anvil names filter what is typed or pasted with it, so a badge character is not accepted
	 * ({@code result & hook.test(c)}: no new branch).
	 */
	boolean inputFilter(String name, ClassNode cn) {
		boolean changed = false;
		java.util.List<MethodNode> wrapped = new java.util.ArrayList<MethodNode>();
		for (MethodNode m : cn.methods) {
			if ((m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != (Opcodes.ACC_STATIC | Opcodes.ACC_PUBLIC)
					|| !(m.desc.equals("(C)Z") || m.desc.equals("(I)Z")) || m.instructions.size() > 60) {
				continue;
			}
			boolean section = false;
			boolean del = false;
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof org.objectweb.asm.tree.IntInsnNode) {
					int v = ((org.objectweb.asm.tree.IntInsnNode) insn).operand;
					section |= insn.getOpcode() == Opcodes.SIPUSH && v == 167;
					del |= insn.getOpcode() == Opcodes.BIPUSH && v == 127;
				}
			}
			if (!section || !del) {
				continue;
			}
			wrapped.add(m);
		}
		for (MethodNode m : wrapped) {
			// The game's method keeps its code under another name (obfuscated stack map frames can mark
			// the argument dead at the returns, so nothing may load it there); a new method of the old
			// name and descriptor calls it: result & hook.test(c). No branches, so no frames.
			MethodNode wrapper = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, m.name, m.desc, null, null);
			m.name = m.name + "$arctic";
			m.access = (m.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC;
			wrapper.instructions.add(new VarInsnNode(Opcodes.ILOAD, 0));
			wrapper.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, name, m.name, m.desc, (cn.access & Opcodes.ACC_INTERFACE) != 0));
			hook(wrapper.instructions, Hooks.ALLOWED, "java/util/function/IntPredicate");
			wrapper.instructions.add(new VarInsnNode(Opcodes.ILOAD, 0));
			wrapper.instructions.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/IntPredicate", "test", "(I)Z", true));
			wrapper.instructions.add(new InsnNode(Opcodes.IAND));
			wrapper.instructions.add(new InsnNode(Opcodes.IRETURN));
			wrapper.maxStack = 3;
			wrapper.maxLocals = 1;
			cn.methods.add(wrapper);
			changed = true;
			once("badge: " + name + "." + wrapper.name + " (typed and pasted badge characters are not accepted)");
		}
		return changed;
	}

	/**
	 * Whether a method reads {@code §} formatting codes ({@code iterateFormatted}). Text is reordered
	 * by one such pass and drawn by a second one without codes ({@code iterate}), where the agent's
	 * own glyph has no marker in front any more: only the first sees text as it was written.
	 */
	static boolean parsesCodes(MethodNode m) {
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.SIPUSH && ((org.objectweb.asm.tree.IntInsnNode) insn).operand == 167) {
				// "c == '§'": the constant is compared, not just used.
				AbstractInsnNode n = next(insn);
				if (n != null && (n.getOpcode() == Opcodes.IF_ICMPNE || n.getOpcode() == Opcodes.IF_ICMPEQ)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Forge's cached display name: a class with a {@code GameProfile} field and a public no-argument
	 * method that starts {@code if (this.F == null) ... this.F = ...} for a field {@code F} of its own
	 * return type, and makes that value with another no-argument method of the class
	 * ({@code Player.getDisplayName()}). At its start {@code this.F = hook(this.F, this)} runs: the
	 * hook gives the cache back, or null when it is stale ({@link Hooks#displayName}). No branches.
	 */
	boolean displayName(String name, ClassNode cn) {
		boolean profileField = false;
		for (FieldNode f : cn.fields) {
			profileField |= (f.access & Opcodes.ACC_STATIC) == 0 && f.desc.equals("L" + GAME_PROFILE + ";");
		}
		if (!profileField) {
			return false;
		}
		boolean changed = false;
		for (MethodNode m : cn.methods) {
			if ((m.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != Opcodes.ACC_PUBLIC
					|| !m.desc.startsWith("()L") || m.instructions.size() > 120) {
				continue;
			}
			Type ret = Type.getReturnType(m.desc);
			if (!gameType(ret)) {
				continue;
			}
			AbstractInsnNode a = first(m);
			AbstractInsnNode b = a == null ? null : next(a);
			AbstractInsnNode c = b == null ? null : next(b);
			if (!(a instanceof VarInsnNode) || a.getOpcode() != Opcodes.ALOAD || ((VarInsnNode) a).var != 0
					|| !(b instanceof FieldInsnNode) || b.getOpcode() != Opcodes.GETFIELD || c == null || c.getOpcode() != Opcodes.IFNONNULL) {
				continue;
			}
			FieldInsnNode cache = (FieldInsnNode) b;
			if (!cache.owner.equals(name) || !cache.desc.equals(ret.getDescriptor())) {
				continue;
			}
			boolean stores = false;
			boolean makes = false;
			for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn.getOpcode() == Opcodes.PUTFIELD) {
					FieldInsnNode put = (FieldInsnNode) insn;
					stores |= put.owner.equals(name) && put.name.equals(cache.name) && put.desc.equals(cache.desc);
				} else if (insn.getOpcode() == Opcodes.INVOKEVIRTUAL) {
					MethodInsnNode call = (MethodInsnNode) insn;
					makes |= call.owner.equals(name) && call.desc.equals(m.desc) && !call.name.equals(m.name);
				}
			}
			if (!stores || !makes) {
				continue;
			}
			InsnList call = new InsnList();
			call.add(new VarInsnNode(Opcodes.ALOAD, 0));
			hook(call, Hooks.DISPLAY, "java/util/function/BiFunction");
			call.add(new VarInsnNode(Opcodes.ALOAD, 0));
			call.add(new FieldInsnNode(Opcodes.GETFIELD, cache.owner, cache.name, cache.desc));
			call.add(new VarInsnNode(Opcodes.ALOAD, 0));
			call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/BiFunction", "apply",
					"(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true));
			call.add(new TypeInsnNode(Opcodes.CHECKCAST, ret.getInternalName()));
			call.add(new FieldInsnNode(Opcodes.PUTFIELD, cache.owner, cache.name, cache.desc));
			m.instructions.insert(call);
			changed = true;
			once("badge: " + name + "." + m.name + " (the cached display name is made again when the badge becomes known)");
		}
		return changed;
	}

	private static AbstractInsnNode first(MethodNode m) {
		AbstractInsnNode n = m.instructions.getFirst();
		while (n != null && n.getOpcode() < 0) {
			n = n.getNext();
		}
		return n;
	}

	private static boolean isDecomposing(MethodNode m, String owner) {
		if ((m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != Opcodes.ACC_STATIC
				|| !m.desc.startsWith("(Ljava/lang/String;") || Type.getReturnType(m.desc) != Type.BOOLEAN_TYPE) {
			return false;
		}
		Type[] args = Type.getArgumentTypes(m.desc);
		Type last = args[args.length - 1];
		return args.length >= 2 && gameType(last) && !last.getInternalName().equals(owner);
	}

	/** 1.13-1.15 font (draws {@code (String, float, float, int)}): its public string methods get {@code text = flat(text)}. */
	boolean flatFont(String name, ClassNode cn) {
		boolean draws = false;
		for (MethodNode m : cn.methods) {
			draws |= (m.access & Opcodes.ACC_PUBLIC) != 0 && (m.access & Opcodes.ACC_STATIC) == 0 && m.desc.equals(FLAT_DRAW);
		}
		if (!draws) {
			return false;
		}
		int n = 0;
		for (MethodNode m : cn.methods) {
			if ((m.access & Opcodes.ACC_PUBLIC) != 0 && (m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) == 0
					&& m.desc.startsWith("(Ljava/lang/String;")) {
				InsnList call = new InsnList();
				hook(call, Hooks.FLAT, "java/util/function/Function");
				call.add(new VarInsnNode(Opcodes.ALOAD, 1));
				call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/Function", "apply",
						"(Ljava/lang/Object;)Ljava/lang/Object;", true));
				call.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/String"));
				call.add(new VarInsnNode(Opcodes.ASTORE, 1));
				m.instructions.insert(call);
				n++;
			}
		}
		Hooks.flatFontHooked = true;
		Log.info("badge: flat text font " + name + " (" + n + " methods)");
		return true;
	}

	/**
	 * At the start of the old font renderer's {@code draw(String, float x, float y, int colour, boolean)}:
	 * {@code x = hook.applyAsLong(x and y bits, colour)} (draws the badge, gives the name's x after it).
	 */
	static InsnList drawCall() {
		InsnList call = new InsnList();
		hook(call, Hooks.DRAW, "java/util/function/LongBinaryOperator");
		call.add(new VarInsnNode(Opcodes.FLOAD, 2));
		call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false));
		call.add(new InsnNode(Opcodes.I2L));
		call.add(new LdcInsnNode(32));
		call.add(new InsnNode(Opcodes.LSHL));
		call.add(new VarInsnNode(Opcodes.FLOAD, 3));
		call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false));
		call.add(new InsnNode(Opcodes.I2L));
		call.add(new LdcInsnNode(0xffffffffL));
		call.add(new InsnNode(Opcodes.LAND));
		call.add(new InsnNode(Opcodes.LOR));
		call.add(new VarInsnNode(Opcodes.ILOAD, 4));
		call.add(new InsnNode(Opcodes.I2L));
		call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/LongBinaryOperator", "applyAsLong", "(JJ)J", true));
		call.add(new InsnNode(Opcodes.L2I));
		call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false));
		call.add(new VarInsnNode(Opcodes.FSTORE, 2));
		return call;
	}

	/** Before every {@code IRETURN} of the old font renderer's width: width = hook.applyAsInt(width). */
	static void widthReturns(MethodNode m) {
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() != Opcodes.IRETURN) {
				continue;
			}
			InsnList call = new InsnList();
			hook(call, Hooks.WIDTH, "java/util/function/IntUnaryOperator");
			call.add(new InsnNode(Opcodes.SWAP));
			call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/IntUnaryOperator", "applyAsInt", "(I)I", true));
			m.instructions.insertBefore(insn, call);
		}
	}

	/** At a method's start: text = hook.apply(text). */
	static InsnList textFilter() {
		return textFilter(Hooks.TEXT, 1);
	}

	/** At a static method's start: text (its first argument, local 0) = hook(text). */
	static InsnList textFilter(String key, int slot) {
		InsnList call = new InsnList();
		hook(call, key, "java/util/function/Function");
		call.add(new VarInsnNode(Opcodes.ALOAD, slot));
		call.add(new MethodInsnNode(Opcodes.INVOKEINTERFACE, "java/util/function/Function", "apply",
				"(Ljava/lang/Object;)Ljava/lang/Object;", true));
		call.add(new TypeInsnNode(Opcodes.CHECKCAST, "java/lang/String"));
		call.add(new VarInsnNode(Opcodes.ASTORE, slot));
		return call;
	}

	/** Pushes the hook object: {@code (type) System.getProperties().get(key)}. */
	static void hook(InsnList call, String key, String type) {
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
