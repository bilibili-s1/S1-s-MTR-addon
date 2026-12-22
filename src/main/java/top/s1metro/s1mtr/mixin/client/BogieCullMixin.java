package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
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
 * <p>
 * 注意 queueBogie 的签名是 {@code (bogieIndex, st, vehicle, light)}，并没有 carNumber：
 * 转向架的 st 锚点在 bogie 位置（车厢中心 ±8.5 格），而判定盒是整节车厢模型。
 * 因此这里先用 bogie 世界坐标反查所属车厢（{@link TrainCullingService#s1mtr$matchBogieCar}），
 * 再用“车厢中心矩阵 + 车厢判定盒 + 车厢 carKey”参与判定，与车身共用同一份结果，
 * 绝不拿 bogie 锚点另起一个假车厢、假标识符。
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
			int light,
			CallbackInfo ci
	) {
		if (!S1mtrConfig.trainCullingEnabled() && !S1mtrConfig.debugWorldHideMode()) {
			return;
		}

		// 第一人称下，玩家乘坐列车的全部转向架都不可见，直接剔除（所有档位）
		if (TrainCullingService.s1mtr$isFirstPerson()
				&& TrainCullingService.s1mtr$isRiding(vehicle)) {
			ci.cancel();
			return;
		}

		// 深度模式（0 档全时隐藏）下转向架也直接剔除
		if (S1mtrConfig.debugWorldHideMode()) {
			ci.cancel();
			return;
		}

		// 乘坐列车时 st 是相机相对坐标（useDefaultOffset=false），无法从 bogie 位置反查车厢号；
		// 保持原行为不在这里剔除（玩家所在车厢本就应保留），避免错配车厢或产生假判定。
		if (storedMatrixTransformations == null || !storedMatrixTransformations.useDefaultOffset) {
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

		// queueBogie 的 st 的 initialTranslate 就是该转向架的世界渲染位置
		final double bogieX = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateX();
		final double bogieY = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateY();
		final double bogieZ = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateZ();

		final TrainCullingService.BogieCarMatch match = TrainCullingService.s1mtr$matchBogieCar(vehicle, bogieX, bogieY, bogieZ);
		if (match == null) {
			// 无法确定所属车厢：保守不剔
			return;
		}
		final int carNumber = match.carNumber;
		final TrainCullingService.CarGeometry geometry = match.geometry;

		// 车厢渲染中心 = bogie 渲染位置 + 几何偏移（与车身 st 锚点同口径）
		final double cx = bogieX + match.offsetX;
		final double cy = bogieY + match.offsetY + 2.0;
		final double cz = bogieZ + match.offsetZ;
		TrainCullingService.get().s1mtr$cacheCarAnchor(vehicle.getId(), carNumber, cx, cy, cz);

		final long carKey = vehicle.getId() * 65536L + carNumber;
		final int precision = S1mtrConfig.trainCullingPrecision();
		final java.util.List<double[]> modelBoxes = TrainCullingService.s1mtr$getCarModelBoxes(
				(VehicleResource) (Object) this, carNumber, match.carCount);
		// 优先用上一帧车身路径的真实模型矩阵：转向架矩阵的旋转来自轨道切线，弯道上与车身朝向
		// 不一致，拿它做深度判定会把明明露在屏幕上的车厢判成被地形挡住（某些角度整节消失）。
		// 车身路径每帧都会刷新该矩阵，隔一帧的位移/转角对剔除判定可忽略。
		final Matrix4f cachedModelToWorld = TrainCullingService.get().s1mtr$getLastBodyModelMatrix(carKey);
		final Matrix4f bogieMatrix = TrainCullingService.s1mtr$getCarWorldMatrix(storedMatrixTransformations);
		final Matrix4f modelToWorld = cachedModelToWorld != null ? cachedModelToWorld
				: bogieMatrix == null ? null
				: new Matrix4f().translation((float) match.offsetX, (float) match.offsetY, (float) match.offsetZ).mul(bogieMatrix);

		if (TrainCullingService.get().s1mtr$evaluateCar(client, camera, camPos, carKey,
				cx, cy, cz, precision,
				geometry.length, geometry.width, geometry.head, geometry.tail,
				modelBoxes, modelToWorld, TrainCullingService.DEBUG_MODEL_BOGIE)) {
			ci.cancel();
		}
	}
}
