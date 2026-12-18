package top.s1metro.s1mtr.mixin.client;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectDoubleImmutablePair;
import org.mtr.mapping.holder.Box;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.DynamicVehicleModel;
import org.mtr.mod.render.StoredMatrixTransformations;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * 在 {@code DynamicVehicleModel.render} 进入时把当前模型的部件包围盒与渲染矩阵放进上下文，
 * 让内层 {@code ModelPropertiesPart.render} 的剔除判定（{@link DynamicVehicleModelCullMixin}）
 * 也用真实模型几何，而不是按车长/车宽估算的车厢盒。
 * <p>
 * 修复：近处贴车但车体在屏幕外时，估算车厢盒因“相机在盒内 → 入射距离 0 → 判可见”
 * 导致部件与车身被缓存成可见而继续提交三角面；实测模型几何判定只有真实屏幕内才判可见。
 */
@Mixin(DynamicVehicleModel.class)
public abstract class DynamicVehicleModelRenderMixin {

	@Inject(
			method = "render(Lorg/mtr/mod/render/StoredMatrixTransformations;Lorg/mtr/mod/data/VehicleExtension;I[IILorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;Z)V",
			at = @At("HEAD")
	)
	private void s1mtr$pushModelContext(
			StoredMatrixTransformations storedMatrixTransformations,
			VehicleExtension vehicle,
			int carNumber,
			int[] scrollingDisplayIndexTracker,
			int light,
			ObjectArrayList<ObjectDoubleImmutablePair<Box>> openDoorways,
			boolean fromResourcePackCreator,
			CallbackInfo ci
	) {
		final DynamicVehicleModel self = (DynamicVehicleModel) (Object) this;
		TrainCullingService.s1mtr$pushModelRenderContext(self, storedMatrixTransformations);
	}

	@Inject(
			method = "render(Lorg/mtr/mod/render/StoredMatrixTransformations;Lorg/mtr/mod/data/VehicleExtension;I[IILorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;Z)V",
			at = @At("RETURN")
	)
	private void s1mtr$popModelContext(
			StoredMatrixTransformations storedMatrixTransformations,
			VehicleExtension vehicle,
			int carNumber,
			int[] scrollingDisplayIndexTracker,
			int light,
			ObjectArrayList<ObjectDoubleImmutablePair<Box>> openDoorways,
			boolean fromResourcePackCreator,
			CallbackInfo ci
	) {
		TrainCullingService.s1mtr$popModelRenderContext();
	}
}
