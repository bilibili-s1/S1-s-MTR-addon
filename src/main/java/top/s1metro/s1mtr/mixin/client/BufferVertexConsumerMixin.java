package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.render.BufferVertexConsumer;
import net.minecraft.client.render.VertexConsumer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.s1metro.s1mtr.service.RenderedGeometryCapture;

/**
 * 装饰几何顶点捕获：贴图/文字路径。
 * <p>
 * MTR 的 {@code drawTextureInWorld} / {@code IDrawing.drawTexture} / 文字渲染最终都通过
 * {@code VertexConsumer.vertex(Matrix4f, x, y, z)} 默认方法变换后调用
 * {@code vertex(double, double, double)}；{@code BufferBuilder} 未覆写该方法，
 * 走 {@code BufferVertexConsumer} 的默认实现，因此在这里注入即可捕获全部贴图/文字顶点。
 * <p>
 * 坐标进入时已经是相机相对视空间（矩阵已在调用方逐点变换）；无捕获上下文时只做一次
 * volatile 读立即返回，不影响正常渲染性能。
 */
@Mixin(BufferVertexConsumer.class)
public interface BufferVertexConsumerMixin {

	@Inject(method = "vertex(DDD)Lnet/minecraft/client/render/VertexConsumer;", at = @At("HEAD"))
	private void s1mtr$captureVertex(double x, double y, double z, CallbackInfoReturnable<VertexConsumer> cir) {
		if (RenderedGeometryCapture.s1mtr$ACTIVE) {
			RenderedGeometryCapture.s1mtr$captureVertex(x, y, z);
		}
	}
}
