package top.s1metro.s1mtr.mixin.client;

import org.mtr.mod.resource.VehicleModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VehicleModel.class)
public abstract class VehicleModelReloadYieldMixin {

	@Inject(method = "<init>", at = @At("TAIL"))
	private void s1mtr$yieldAfterInit(CallbackInfo ci) {
		// 资源包重载时每构造一个 VehicleModel 就让出 CPU，避免主线程长时间阻塞导致无响应
		Thread.yield();
	}
}
