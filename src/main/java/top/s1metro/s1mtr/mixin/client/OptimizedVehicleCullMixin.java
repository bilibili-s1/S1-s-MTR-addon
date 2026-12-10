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
 * 优化渲染路径的剔除拦截。
 * <p>
 * MTR 4.x 中 OptimizedRenderer.hasOptimizedRendering() 恒为 true，车身主体走
 * {@code VehicleResource.queue(...)} → {@code OptimizedRendererWrapper.queue} → OptimizedRenderer
 * 批量绘制，完全绕过 ModelPropertiesPart.render。因此原先只注入旧路径的
 * DynamicVehicleModelCullMixin 只剔除了门/显示屏等附属部件，车身主体仍然可见。
 * <p>
 * 本 Mixin 在 queue HEAD 用与旧路径相同的可见性判定剔除车身主体；判定经
 * {@link TrainCullingService#s1mtr$evaluateCar} 按帧按车厢缓存，与旧路径共享，
 * 保证 5 tick 延迟计数每帧只累计一次。
 */
@Mixin(VehicleResource.class)
public abstract class OptimizedVehicleCullMixin {

	@Inject(
			method = "queue(Lorg/mtr/mod/render/StoredMatrixTransformations;Lorg/mtr/mod/data/VehicleExtension;IIIZ)V",
			at = @At("HEAD"),
			cancellable = true
	)
	private void s1mtr$cullOptimizedCar(
			StoredMatrixTransformations storedMatrixTransformations,
			VehicleExtension vehicle,
			int carNumber, int carCount, int light, boolean doorsClosed,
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

		// 渲染锚点 = initialTranslate + 2Y，与旧路径及 freeze 保持同一基准
		double cx = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateX();
		double cy = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateY() + 2.0;
		double cz = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateZ();
		TrainCullingService.get().s1mtr$cacheCarAnchor(vehicle.getId(), carNumber, cx, cy, cz);

		TrainCullingService.CarGeometry geometry = TrainCullingService.s1mtr$getCarGeometry(vehicle, carNumber);
		long carKey = vehicle.getId() * 65536L + carNumber;
		if (TrainCullingService.get().s1mtr$evaluateCar(client, camera, camPos, carKey,
				cx, cy, cz, S1mtrConfig.trainCullingPrecision(),
				geometry == null ? 0.0 : geometry.length,
				geometry == null ? 0.0 : geometry.width,
				geometry == null ? null : geometry.head,
				geometry == null ? null : geometry.tail)) {
			ci.cancel();
		}
	}
}
