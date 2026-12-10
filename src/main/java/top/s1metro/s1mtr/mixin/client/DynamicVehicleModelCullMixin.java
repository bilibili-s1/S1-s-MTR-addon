package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectDoubleImmutablePair;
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

		TrainCullingService.CarGeometry geometry = TrainCullingService.s1mtr$getCarGeometry(vehicle, carNumber);
		int precision = S1mtrConfig.trainCullingPrecision();
		long carKey = vehicle.getId() * 65536L + carNumber;

		// 1-4 档统一走车厢级判定：4 档检查点由 s1mtr$generateCheckPoints 在车厢内部
		// 均匀布点（中心 + 头尾 + 角点 + 8 个均匀点），两条渲染路径共享同一帧缓存。
		// 服务层的 part 级判定代码暂留，便于后续切回逐部件剔除。
		if (TrainCullingService.get().s1mtr$evaluateCar(client, camera, camPos, carKey,
				cx, cy, cz, precision,
				geometry == null ? 0.0 : geometry.length,
				geometry == null ? 0.0 : geometry.width,
				geometry == null ? null : geometry.head,
				geometry == null ? null : geometry.tail)) {
			TrainCullingService.get().s1mtr$countCancelledComponent();
			ci.cancel();
		}
	}
}
