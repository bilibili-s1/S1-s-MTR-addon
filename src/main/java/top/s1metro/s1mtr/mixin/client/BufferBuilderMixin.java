package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.render.BufferBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.RenderedGeometryCapture;

/**
 * 装饰几何顶点捕获：模型部件路径（ModelPart）。
 * <p>
 * MTR 屏蔽门/安全门门扇通过 {@code ModelPart.render} 绘制，其 {@code Cuboid.renderCuboid}
 * 直接调用 9 参 {@code BufferBuilder.vertex(x,y,z, r,g,b,a, u,v, overlay, light, nx,ny,nz)}
 * 覆写（不经过 {@code vertex(double,double,double)}），因此需要单独在这里捕获。
 * <p>
 * 坐标进入时已经是相机相对视空间；无捕获上下文时只做一次 volatile 读立即返回。
 */
@Mixin(BufferBuilder.class)
public abstract class BufferBuilderMixin {

	@Inject(
			method = "vertex(FFFFFFFFFIIFFF)V",
			at = @At("HEAD")
	)
	private void s1mtr$captureVertex(float x, float y, float z,
									 float red, float green, float blue, float alpha,
									 float u, float v, int overlay, int light,
									 float normalX, float normalY, float normalZ, CallbackInfo ci) {
		if (RenderedGeometryCapture.s1mtr$ACTIVE) {
			RenderedGeometryCapture.s1mtr$captureVertex(x, y, z);
		}
	}
}
