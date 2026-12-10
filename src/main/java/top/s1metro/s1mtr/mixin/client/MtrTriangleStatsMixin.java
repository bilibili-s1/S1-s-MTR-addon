package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.render.object.VertexArray;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * 统计 MTR 每帧提交的三角面数，供 F3 显示。
 * VertexArray.draw() 内部以索引数调用 glDrawElements(GL_TRIANGLES, ...)，索引数/3 即三角形数。
 */
@Mixin(VertexArray.class)
public abstract class MtrTriangleStatsMixin {

	@Inject(method = "draw()V", at = @At("HEAD"))
	private void s1mtr$countTriangles(CallbackInfo ci) {
		VertexArray self = (VertexArray) (Object) this;
		TrainCullingService.get().s1mtr$addTriangles(self.indexBuffer.getVertexCount() / 3);
	}
}
