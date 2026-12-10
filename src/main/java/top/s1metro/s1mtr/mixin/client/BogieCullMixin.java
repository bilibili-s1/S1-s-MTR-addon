package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.StoredMatrixTransformations;
import org.mtr.mod.resource.VehicleResource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * 转向架（bogie）剔除拦截。MTR 的转向架走独立的 queueBogie 路径，
 * 原先两条剔除 Mixin（车身主体 queue、附属部件 ModelPropertiesPart.render）都覆盖不到。
 * <p>
 * 所有档位统一跟随所属车厢的剔除缓存结果，与车身主体/附属部件同口径，
 * 避免车厢可见但转向架因自身检查点被遮挡而单独消失。
 * 玩家乘坐的车厢（useDefaultOffset=false）跳过。
 */
@Mixin(VehicleResource.class)
public abstract class BogieCullMixin {

	@Inject(
			method = "queueBogie(ILorg/mtr/mod/render/StoredMatrixTransformations;Lorg/mtr/mod/data/VehicleExtension;I)V",
			at = @At("HEAD"),
			cancellable = true
	)
	private void s1mtr$cullBogie(
			int bogieIndex,
			StoredMatrixTransformations storedMatrixTransformations,
			VehicleExtension vehicle,
			int carNumber,
			CallbackInfo ci
	) {
		if (!S1mtrConfig.trainCullingEnabled()) {
			return;
		}
		if (!storedMatrixTransformations.useDefaultOffset) {
			return;
		}

		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null || client.player == null) {
			return;
		}
		Camera camera = ((GameRendererAccessor) client.gameRenderer).s1mtr$getCamera();
		if (camera == null) {
			return;
		}
		Vec3d camPos = camera.getPos();

		long carKey = vehicle.getId() * 65536L + carNumber;
		int precision = S1mtrConfig.trainCullingPrecision();

		// 跟随车厢剔除结果（按帧缓存，与车身主体/附属部件共享）
		double cx = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateX();
		double cy = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateY() + 2.0;
		double cz = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateZ();
		TrainCullingService.CarGeometry geometry = TrainCullingService.s1mtr$getCarGeometry(vehicle, carNumber);
		if (TrainCullingService.get().s1mtr$evaluateCar(client, camera, camPos, carKey,
				cx, cy, cz, precision,
				geometry == null ? 0.0 : geometry.length,
				geometry == null ? 0.0 : geometry.width,
				geometry == null ? null : geometry.head,
				geometry == null ? null : geometry.tail)) {
			ci.cancel();
		}
	}
}
