package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.holder.Vector3d;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mod.render.StoredMatrixTransformations;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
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
		if (!S1mtrConfig.debugGeometryEnabled() || graphicsHolder == null) {
			return;
		}
		final StoredMatrixTransformationsAccessor acc = (StoredMatrixTransformationsAccessor) (Object) this;
		if (!acc.s1mtr$useDefaultOffset()) {
			return;
		}
		final long key = TextureWireframeService.s1mtr$resolveAnchorKey(
				acc.s1mtr$getInitialTranslateX(),
				acc.s1mtr$getInitialTranslateY(),
				acc.s1mtr$getInitialTranslateZ());
		if (key == TextureWireframeService.NO_TARGET) {
			return;
		}
		// transform 内部紧接着会 push() 一次，lambda 末尾 pop()；记录 push 后的深度用于配对弹出
		final int depth = ((GraphicsHolderAccessor) (Object) graphicsHolder).s1mtr$getMatrixPushes() + 1;
		TextureWireframeService.s1mtr$pushDeferredAnchor(graphicsHolder, depth, key);
	}
}
