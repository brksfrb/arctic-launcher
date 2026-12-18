//#if MC >= 1.14
package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * The widget restyles hook vanilla draw calls that other mods hook too (Temple client redirects the same
 * blitSprite in EditBox). Mixin allows one @Redirect per call site, so these must be chain-friendly
 * MixinExtras @WrapOperation handlers (crash #1092).
 */
class WidgetRestyleChainTest {
	private static final String[] MIXINS = {"EditBoxMixin", "CheckboxMixin", "AbstractSliderButtonMixin"};

	@Test
	void widgetRestylesWrapInsteadOfRedirect() throws IOException {
		for (String name : MIXINS) {
			ClassNode mixin = read("com/arcticlauncher/mod/mixin/" + name);
			int wraps = 0;
			for (MethodNode m : mixin.methods) {
				for (AnnotationNode a : annotations(m)) {
					assertFalse(a.desc.endsWith("/Redirect;"), name + "." + m.name + " is a @Redirect: it breaks other mods' hooks on the same call");
					if (a.desc.endsWith("/WrapOperation;")) {
						wraps++;
						assertTrue(m.desc.contains("Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;"),
								name + "." + m.name + " takes no Operation to pass the call on");
					}
				}
			}
			assertTrue(wraps > 0, name + " has no @WrapOperation handler");
		}
	}

	private static List<AnnotationNode> annotations(MethodNode m) {
		List<AnnotationNode> all = new ArrayList<>();
		if (m.visibleAnnotations != null) all.addAll(m.visibleAnnotations);
		if (m.invisibleAnnotations != null) all.addAll(m.invisibleAnnotations);
		return all;
	}

	private static ClassNode read(String name) throws IOException {
		try (InputStream in = WidgetRestyleChainTest.class.getClassLoader().getResourceAsStream(name + ".class")) {
			assertNotNull(in, name + " not on the test classpath");
			ClassNode node = new ClassNode();
			new ClassReader(in).accept(node, ClassReader.SKIP_FRAMES);
			return node;
		}
	}
}
//#endif
