package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.holder.Vector3d;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mod.render.MainRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.RenderedGeometryCapture;

/**
 * MTR 延迟渲染 pass 边界标记。
 * <p>
 * {@code MainRenderer.render} 执行所有 scheduleRender 入队的 lambda（装饰方块/列车/轨道等）。
 * 顶点捕获用它识别“当前处于 MTR 延迟渲染中”，以便对未走 {@code StoredMatrixTransformations}
 * 的手动平移到方块锚点的渲染（如 PIDS）建立归属上下文；普通世界/界面渲染不会触发该探测。
 */
@Mixin(MainRenderer.class)
public abstract class MainRendererMixin {

	@Inject(
			method = "render(Lorg/mtr/mapping/mapper/GraphicsHolder;Lorg/mtr/mapping/holder/Vector3d;)V",
			at = @At("HEAD")
	)
	private static void s1mtr$onDeferredRenderStart(GraphicsHolder graphicsHolder, Vector3d cameraPos, CallbackInfo ci) {
		RenderedGeometryCapture.s1mtr$setDeferredPass(true);
	}

	@Inject(
			method = "render(Lorg/mtr/mapping/mapper/GraphicsHolder;Lorg/mtr/mapping/holder/Vector3d;)V",
			at = @At("RETURN")
	)
	private static void s1mtr$onDeferredRenderEnd(GraphicsHolder graphicsHolder, Vector3d cameraPos, CallbackInfo ci) {
		RenderedGeometryCapture.s1mtr$setDeferredPass(false);
	}
}
