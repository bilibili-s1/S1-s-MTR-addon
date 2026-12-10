package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.holder.Vector3d;
import org.mtr.mod.render.RenderVehicles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * 列车渲染帧入口：每帧清理剔除缓存与统计。
 * 具体可见性判定统一由 {@link TrainCullingService#s1mtr$evaluateCar} 承担，
 * 避免在多个 mixin 中重复实现视锥判定导致口径不一致。
 */
@Mixin(RenderVehicles.class)
public abstract class VehicleRenderCullMixin {

	@Inject(method = "render(JLorg/mtr/mapping/holder/Vector3d;)V", at = @At("HEAD"))
	private static void s1mtr$clearCullCache(long millisElapsed, Vector3d camPos, CallbackInfo ci) {
		TrainCullingService.get().clear();
	}
}
