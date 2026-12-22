package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.util.math.MatrixStack;
import org.joml.Matrix4f;
import org.mtr.mapping.holder.Direction;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.RenderedGeometryCapture;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TextureWireframeService;

/**
 * 动态文字/贴图真实渲染平面采样。
 * <p>
 * MTR 所有世界空间贴图（铁路标牌、PIDS、站名、路线牌、时钟等）最终都走
 * {@link GraphicsHolder#drawTextureInWorld}：参数为 4 个角点局部坐标，
 * 顶点使用 {@code matrixStack.peek().getPositionMatrix()} 变换到相机视空间。
 * 在方法入口读取这四个角点，经矩阵变换 + 相机逆旋转还原为世界坐标，
 * 交给 {@link TextureWireframeService} 缓存成贴合实际文字/贴图的线框平面。
 */
@Mixin(GraphicsHolder.class)
public abstract class GraphicsHolderMixin {

	@Inject(
			method = "drawTextureInWorld(FFFFFFFFFFFFFFFFLorg/mtr/mapping/holder/Direction;II)V",
			at = @At("HEAD")
	)
	private void s1mtr$captureTexturePlane(
			float x1, float y1, float z1,
			float x2, float y2, float z2,
			float x3, float y3, float z3,
			float x4, float y4, float z4,
			float u0, float u1, float v1, float v0,
			Direction direction, int color, int light, CallbackInfo ci
	) {
		if (!S1mtrConfig.debugGeometryEnabled()) {
			return;
		}
		final MatrixStack stack = ((GraphicsHolderAccessor) (Object) this).s1mtr$getMatrixStack();
		if (stack == null) {
			return;
		}
		final Matrix4f positionMatrix = stack.peek().getPositionMatrix();
		final int pushes = ((GraphicsHolderAccessor) (Object) this).s1mtr$getMatrixPushes();
		TextureWireframeService.s1mtr$capturePlane((GraphicsHolder) (Object) this, pushes, positionMatrix,
				x1, y1, z1, x2, y2, z2, x3, y3, z3, x4, y4, z4);
	}

	/**
	 * 与 {@link StoredMatrixTransformationsMixin} / 即时渲染上下文配对：
	 * 矩阵栈回落到进入深度时弹出对应的延迟锚点；回落到 1（createInstanceSafe 收尾的
	 * 最后一次 pop）时清理方块实体即时渲染上下文。
	 */
	@Inject(method = "pop()V", at = @At("HEAD"))
	private void s1mtr$onPop(CallbackInfo ci) {
		final GraphicsHolder self = (GraphicsHolder) (Object) this;
		final int pushes = ((GraphicsHolderAccessor) (Object) this).s1mtr$getMatrixPushes();
		TextureWireframeService.s1mtr$popDeferredAnchor(self, pushes);
		RenderedGeometryCapture.s1mtr$popDeferredAnchor(self, pushes);
		if (pushes <= 1) {
			TextureWireframeService.s1mtr$clearImmediate();
			RenderedGeometryCapture.s1mtr$clearImmediate();
		}
	}

	/**
	 * 顶点几何捕获归属探测：PIDS 等未走 StoredMatrixTransformations 的延迟渲染会直接把
	 * GraphicsHolder 平移到方块锚点（pos - cameraPos + 0.5），在这里识别并建立临时上下文。
	 */
	@Inject(method = "translate(DDD)V", at = @At("HEAD"))
	private void s1mtr$probeTranslate(double x, double y, double z, CallbackInfo ci) {
		final int pushes = ((GraphicsHolderAccessor) (Object) this).s1mtr$getMatrixPushes();
		RenderedGeometryCapture.s1mtr$probeTranslate((GraphicsHolder) (Object) this, pushes, x, y, z);
	}
}
