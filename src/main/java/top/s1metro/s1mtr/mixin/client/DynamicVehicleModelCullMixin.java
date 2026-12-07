package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.mtr.core.data.VehicleCar;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectDoubleImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mapping.holder.Box;
import org.mtr.mapping.holder.Identifier;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.StoredMatrixTransformations;
import org.mtr.mod.resource.ModelPropertiesPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

@Mixin(ModelPropertiesPart.class)
public abstract class DynamicVehicleModelCullMixin {

	@Inject(
			method = "render(Lorg/mtr/mapping/holder/Identifier;Lorg/mtr/mod/render/StoredMatrixTransformations;Lorg/mtr/mod/data/VehicleExtension;I[IILorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;Z)V",
			at = @At("HEAD"),
			cancellable = true
	)
	private void s1mtr$cullPart(
			Identifier texture,
			StoredMatrixTransformations storedMatrixTransformations,
			VehicleExtension vehicle,
			int carNumber,
			int[] scrollingDisplayIndexTracker,
			int light,
			ObjectArrayList<ObjectDoubleImmutablePair<Box>> openDoorways,
			boolean fromResourcePackCreator,
			CallbackInfo ci
	) {
		// 始终注册车辆，供 /getcarpos 与 /s1ray freeze 查询（不依赖剔除是否开启）
		TrainCullingService.get().s1mtr$registerRenderedVehicle(vehicle);

		// 非默认偏移的部件不代表车厢锚点，不参与缓存与剔除
		if (!storedMatrixTransformations.useDefaultOffset) {
			return;
		}

		// F3 统计：进入渲染的组件 +1，先按已渲染计入，剔除时回退
		TrainCullingService.get().s1mtr$countComponent();
		TrainCullingService.get().s1mtr$countRenderedComponent();

		// 缓存真实渲染锚点（向上2格），供 /s1ray freeze 使用；不依赖剔除开关
		double cx = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateX();
		double cy = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateY() + 2.0;
		double cz = ((StoredMatrixTransformationsAccessor) storedMatrixTransformations).s1mtr$getInitialTranslateZ();
		TrainCullingService.get().s1mtr$cacheCarAnchor(vehicle.getId(), carNumber, cx, cy, cz);

		if (!S1mtrConfig.trainCullingEnabled()) {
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

		// 从 MTR 内部位置算法获取该车厢的头尾 bogie 位置、车厢长度和宽度
		Vector headPos = null;
		Vector tailPos = null;
		double carLength = 0.0;
		double carWidth = 0.0;
		try {
			ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
					vehicle.getVehicleCarsAndPositions();
			if (cars != null && carNumber >= 0 && carNumber < cars.size()) {
				ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>> carEntry =
						cars.get(carNumber);
				VehicleCar car = carEntry.left();
				if (car != null) {
					carLength = car.getLength();
					carWidth = car.getWidth();
				}
				ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> positions = carEntry.right();
				if (positions != null && !positions.isEmpty()) {
					headPos = positions.get(0).left();
					tailPos = positions.get(positions.size() - 1).left();
				}
			}
		} catch (Exception ignored) {
		}

		int precision = S1mtrConfig.trainCullingPrecision();

		// 按档位做视锥体 + 射线遮挡检测。全遮挡需连续 5 帧才剔除，避免检查点在孔洞间快速移动导致闪现
		boolean visible = TrainCullingService.isCarVisible(client, camera, camPos, cx, cy, cz, precision, carLength, carWidth, headPos, tailPos);
		long carKey = vehicle.getId() * 65536L + carNumber;
		if (TrainCullingService.get().s1mtr$shouldCull(carKey, visible)) {
			TrainCullingService.get().s1mtr$countCancelledComponent();
			ci.cancel();
		}
	}
}
