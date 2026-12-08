//#if MC >= 26.1
package com.arcticlauncher.mod;

//#if MC >= 26.3
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//#else
import com.mojang.blaze3d.pipeline.RenderPipeline;
//#endif
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;
import org.jspecify.annotations.Nullable;

/**
 * Many flat rectangles as one GUI piece. The game compares every new piece with
 * the earlier ones to stack them, so an outline drawn as dozens of fills made
 * a screen of tiles quadratic; as one piece it costs a single comparison.
 */
final class FillBatch implements GuiElementRenderState {
	private static final MethodHandle SCISSOR_STACK;
	private static final MethodHandle PEEK;

	static {
		MethodHandle stack = null;
		MethodHandle peek = null;
		try {
			java.lang.reflect.Field field = GuiGraphicsExtractor.class.getDeclaredField("scissorStack");
			field.setAccessible(true);
			java.lang.reflect.Method method = field.getType().getDeclaredMethod("peek");
			method.setAccessible(true);
			stack = MethodHandles.lookup().unreflectGetter(field);
			peek = MethodHandles.lookup().unreflect(method);
		} catch (ReflectiveOperationException | RuntimeException e) {
			// No scissor to read: the rectangles are drawn one by one instead.
		}
		SCISSOR_STACK = stack;
		PEEK = peek;
	}

	private final Matrix3x2f pose;
	private final int[] rects;
	private final @Nullable ScreenRectangle scissor;
	private final @Nullable ScreenRectangle bounds;

	private FillBatch(Matrix3x2f pose, int[] rects, @Nullable ScreenRectangle scissor) {
		this.pose = pose;
		this.rects = rects;
		this.scissor = scissor;
		int x0 = Integer.MAX_VALUE;
		int y0 = Integer.MAX_VALUE;
		int x1 = Integer.MIN_VALUE;
		int y1 = Integer.MIN_VALUE;
		for (int k = 0; k < rects.length; k += 5) {
			x0 = Math.min(x0, rects[k]);
			y0 = Math.min(y0, rects[k + 1]);
			x1 = Math.max(x1, rects[k + 2]);
			y1 = Math.max(y1, rects[k + 3]);
		}
		ScreenRectangle area = new ScreenRectangle(x0, y0, x1 - x0, y1 - y0).transformMaxBounds(pose);
		this.bounds = scissor != null ? scissor.intersection(area) : area;
	}

	static boolean add(GuiGraphicsExtractor g, int[] rects, int n) {
		if (n < 1 || PEEK == null) {
			return false;
		}
		ScreenRectangle scissor;
		try {
			scissor = (ScreenRectangle) PEEK.invoke(SCISSOR_STACK.invoke(g));
		} catch (Throwable e) {
			return false;
		}
		int[] copy = java.util.Arrays.copyOf(rects, n * 5);
		((com.arcticlauncher.mod.mixin.GuiGraphicsStateAccess) g).arctic$guiRenderState()
				.addGuiElement(new FillBatch(new Matrix3x2f(g.pose()), copy, scissor));
		return true;
	}

	@Override
	public void buildVertices(VertexConsumer out) {
		for (int k = 0; k < rects.length; k += 5) {
			float x0 = rects[k];
			float y0 = rects[k + 1];
			float x1 = rects[k + 2];
			float y1 = rects[k + 3];
			int color = rects[k + 4];
			out.addVertexWith2DPose(pose, x0, y0).setColor(color);
			out.addVertexWith2DPose(pose, x0, y1).setColor(color);
			out.addVertexWith2DPose(pose, x1, y1).setColor(color);
			out.addVertexWith2DPose(pose, x1, y0).setColor(color);
		}
	}

	@Override
	public RenderPipeline pipeline() {
		return RenderPipelines.GUI;
	}

	@Override
	public TextureSetup textureSetup() {
		return TextureSetup.noTexture();
	}

	@Override
	public @Nullable ScreenRectangle scissorArea() {
		return scissor;
	}

	@Override
	public @Nullable ScreenRectangle bounds() {
		return bounds;
	}
}
//#endif
