import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Forge 1.16.5's WorldRenderer calls the 5-arg setupFog overload directly. The remapped
 * Fabric mixin still injects HEAD/RETURN on the 4-arg SRG stub, which nothing calls.
 * Retarget those two injectors and add the extra float argument Forge passes.
 */
public final class PatchSkyFog1165 {
	static final String MIXIN = "com/arcticlauncher/mod/mixin/SkyFogOldMixin.class";
	static final String OLD = "func_228372_a_(Lnet/minecraft/client/renderer/ActiveRenderInfo;Lnet/minecraft/client/renderer/FogRenderer$FogType;FZ)V";
	static final String NEW = "setupFog(Lnet/minecraft/client/renderer/ActiveRenderInfo;Lnet/minecraft/client/renderer/FogRenderer$FogType;FZF)V";

	static byte[] readAll(InputStream in) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[8192];
		int n;
		while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
		return out.toByteArray();
	}

	static AnnotationNode annotation(MethodNode method, String desc) {
		if (method.visibleAnnotations != null) {
			for (AnnotationNode a : method.visibleAnnotations) if (desc.equals(a.desc)) return a;
		}
		if (method.invisibleAnnotations != null) {
			for (AnnotationNode a : method.invisibleAnnotations) if (desc.equals(a.desc)) return a;
		}
		return null;
	}

	@SuppressWarnings("unchecked")
	static boolean retarget(AnnotationNode inject) {
		if (inject == null || inject.values == null) return false;
		for (int i = 0; i < inject.values.size(); i += 2) {
			if (!"method".equals(inject.values.get(i))) continue;
			Object value = inject.values.get(i + 1);
			if (value instanceof List) {
				List<Object> methods = (List<Object>) value;
				for (int j = 0; j < methods.size(); j++) {
					if (OLD.equals(methods.get(j))) {
						methods.set(j, NEW);
						return true;
					}
				}
			}
		}
		return false;
	}

	static void addPartialArg(MethodNode method) {
		Type[] args = Type.getArgumentTypes(method.desc);
		Type[] next = new Type[args.length + 1];
		System.arraycopy(args, 0, next, 0, args.length - 1);
		next[args.length - 1] = Type.FLOAT_TYPE;
		next[args.length] = args[args.length - 1];
		method.desc = Type.getMethodDescriptor(Type.VOID_TYPE, next);
		method.signature = null;
		int slot = 0;
		for (int i = 0; i < next.length; i++) slot += next[i].getSize();
		method.maxLocals = Math.max(method.maxLocals, slot);
	}

	static byte[] patch(byte[] data) throws Exception {
		ClassNode node = new ClassNode();
		new ClassReader(data).accept(node, 0);
		int patched = 0;
		for (MethodNode method : node.methods) {
			if (!method.name.equals("arctic$enter") && !method.name.equals("arctic$leave")) continue;
			if (!retarget(annotation(method, "Lorg/spongepowered/asm/mixin/injection/Inject;"))) {
				throw new IllegalStateException(method.name + " is not injected into " + OLD);
			}
			addPartialArg(method);
			patched++;
		}
		if (patched != 2) throw new IllegalStateException("expected to retarget 2 SkyFog injectors, got " + patched);
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	public static void main(String[] args) throws Exception {
		Path jar = Paths.get(args[0]);
		Path tmp = jar.resolveSibling(jar.getFileName().toString() + ".skyfog");
		boolean patched = false;
		ZipFile in = new ZipFile(jar.toFile());
		ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp));
		try {
			Enumeration<? extends ZipEntry> entries = in.entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				byte[] data;
				InputStream stream = in.getInputStream(entry);
				try {
					data = readAll(stream);
				} finally {
					stream.close();
				}
				if (MIXIN.equals(entry.getName())) {
					data = patch(data);
					patched = true;
				}
				out.putNextEntry(new ZipEntry(entry.getName()));
				out.write(data);
				out.closeEntry();
			}
		} finally {
			out.close();
			in.close();
		}
		if (!patched) {
			Files.deleteIfExists(tmp);
			throw new IllegalStateException(MIXIN + " missing from " + jar);
		}
		Files.deleteIfExists(jar);
		Files.move(tmp, jar);
		System.out.println("retargeted SkyFogOldMixin enter/leave to Forge setupFog");
	}
}
