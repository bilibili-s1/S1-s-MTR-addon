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

	private static long lastMissingLogMs = 0L;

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
		if (!S1mtrConfig.trainCullingEnabled() && !S1mtrConfig.debugWorldHideMode()) {
			return;
		}
		// 乘坐列车时也要参与剔除；仅玩家所在那一节强制保留（深度模式下全时剔除，不再豁免）
		if (!S1mtrConfig.debugWorldHideMode() && TrainCullingService.get().s1mtr$isRiding(vehicle)
				&& TrainCullingService.get().s1mtr$getRidingCarNumber(vehicle) == carNumber) {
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

		// 渲染锚点 = initialTranslate + 2Y；乘坐列车时 initialTranslate 是相对偏移，
		// 需退化为 bogie 几何中点推导世界坐标。
		double initialX = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateX();
		double initialY = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateY();
		double initialZ = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateZ();
		double[] anchor = TrainCullingService.s1mtr$resolveWorldAnchor(
				storedMatrixTransformations, vehicle, carNumber, initialX, initialY, initialZ);
		if (anchor == null) {
			return;
		}
		double cx = anchor[0], cy = anchor[1], cz = anchor[2];
		TrainCullingService.get().s1mtr$cacheCarAnchor(vehicle.getId(), carNumber, cx, cy, cz);

		TrainCullingService.CarGeometry geometry = TrainCullingService.s1mtr$getCarGeometry(vehicle, carNumber);
		long carKey = vehicle.getId() * 65536L + carNumber;
		// 判定用真实 MTR 模型部件包围盒 + 本车厢实际渲染矩阵，不再拿示意线框/估算车厢盒当依据
		final java.util.List<double[]> modelBoxes = TrainCullingService.s1mtr$getCarModelBoxes(
				(org.mtr.mod.resource.VehicleResource) (Object) this, carNumber, carCount);
		final org.joml.Matrix4f modelToWorld = TrainCullingService.s1mtr$getCarWorldMatrix(storedMatrixTransformations);
		final long dbgNow = System.currentTimeMillis();
		if ((modelBoxes == null || modelToWorld == null) && dbgNow - lastMissingLogMs > 800L) {
			lastMissingLogMs = dbgNow;
			top.s1metro.s1mtr.S1mtraddon.LOGGER.info("[s1cull] missing model data: boxes={} matrix={} car={}/{} useDefaultOffset={}",
					modelBoxes == null ? "null" : modelBoxes.size(), modelToWorld,
					carNumber, carCount, storedMatrixTransformations != null && storedMatrixTransformations.useDefaultOffset);
		}
		if (TrainCullingService.get().s1mtr$evaluateCar(client, camera, camPos, carKey,
				cx, cy, cz, S1mtrConfig.trainCullingPrecision(),
				geometry == null ? 0.0 : geometry.length,
				geometry == null ? 0.0 : geometry.width,
				geometry == null ? null : geometry.head,
				geometry == null ? null : geometry.tail,
				modelBoxes, modelToWorld, TrainCullingService.DEBUG_MODEL_BODY)) {
			ci.cancel();
		}
	}
}
