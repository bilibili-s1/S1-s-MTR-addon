package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.holder.Vector3d;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mod.render.StoredMatrixTransformations;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.RenderedGeometryCapture;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TextureWireframeService;

/**
 * 延迟渲染锚点归属。
 * <p>
 * MTR 装饰方块把贴图绘制（标牌/PIDS/站名/路线牌/时钟等）通过
 * {@code MainRenderer.scheduleRender} 延后到实体 pass 执行，每个 lambda 开头
 * {@code storedMatrixTransformations.transform(graphicsHolder, cameraPos)}：
 * 其中 {@code initialTranslate} 就是所属方块的真实世界锚点（如铁路标牌为
 * {@code (posX+0.5, posY+0.53125, posZ+0.5)}），并 push 一次矩阵栈、lambda 末尾 pop。
 * 这里在 transform 入口按锚点解析出所属装饰方块，压入按「GraphicsHolder + 矩阵栈深度」配对的
 * 上下文栈；期间所有 {@code drawTextureInWorld} 采样直接归属该方块，不再按距离猜测，
 * 避免列车/电梯等其他 MTR 贴图被就近误归到标牌目标上。
 */
@Mixin(StoredMatrixTransformations.class)
public abstract class StoredMatrixTransformationsMixin {

	@Inject(
			method = "transform(Lorg/mtr/mapping/mapper/GraphicsHolder;Lorg/mtr/mapping/holder/Vector3d;)V",
			at = @At("HEAD")
	)
	private void s1mtr$pushDeferredAnchor(GraphicsHolder graphicsHolder, Vector3d cameraPos, CallbackInfo ci) {
		// transform 内部的初始 translate 不是“手动平移到锚点”，标记后让平移探测跳过
		RenderedGeometryCapture.s1mtr$setInStoredTransform(true);
		if (graphicsHolder == null) {
			return;
		}
		final boolean capture = RenderedGeometryCapture.s1mtr$captureEnabled();
		final boolean debugPlanes = S1mtrConfig.debugGeometryEnabled();
		if (!capture && !debugPlanes) {
			return;
		}
		final StoredMatrixTransformationsAccessor acc = (StoredMatrixTransformationsAccessor) (Object) this;
		if (!acc.s1mtr$useDefaultOffset()) {
			return;
		}
		final double ax = acc.s1mtr$getInitialTranslateX();
		final double ay = acc.s1mtr$getInitialTranslateY();
		final double az = acc.s1mtr$getInitialTranslateZ();
		final long key = TextureWireframeService.s1mtr$resolveAnchorKey(ax, ay, az);
		if (key == TextureWireframeService.NO_TARGET) {
			if (capture) {
				RenderedGeometryCapture.s1mtr$noteAnchorMiss();
			}
			return;
		}
		// transform 内部紧接着会 push() 一次，lambda 末尾 pop()；记录 push 后的深度用于配对弹出
		final int depth = ((GraphicsHolderAccessor) (Object) graphicsHolder).s1mtr$getMatrixPushes() + 1;
		if (debugPlanes) {
			TextureWireframeService.s1mtr$pushDeferredAnchor(graphicsHolder, depth, key);
		}
		if (capture) {
			RenderedGeometryCapture.s1mtr$pushDeferredAnchor(graphicsHolder, depth, key, ax, ay, az);
		}
	}

	@Inject(
			method = "transform(Lorg/mtr/mapping/mapper/GraphicsHolder;Lorg/mtr/mapping/holder/Vector3d;)V",
			at = @At("RETURN")
	)
	private void s1mtr$clearStoredTransformFlag(GraphicsHolder graphicsHolder, Vector3d cameraPos, CallbackInfo ci) {
		RenderedGeometryCapture.s1mtr$setInStoredTransform(false);
	}
}
