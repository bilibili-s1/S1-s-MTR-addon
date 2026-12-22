package top.s1metro.s1mtr.mixin.client;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mapping.holder.Box;
import org.mtr.mod.render.DynamicVehicleModel;
import org.mtr.mod.resource.OptimizedModelWrapper;
import org.mtr.mod.resource.PartCondition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.ModelGeometryService;

/**
 * 在 {@code DynamicVehicleModel.writeFloorsAndDoorways} 清空模型材质组/OBJ 表之前，
 * 用真实渲染顶点捕获几何包围盒（bbmodel 重放 MaterialGroup consumers，OBJ 读 rawModel）。
 */
@Mixin(DynamicVehicleModel.class)
public abstract class DynamicVehicleModelGeometryMixin {

	@Inject(method = "writeFloorsAndDoorways", at = @At("HEAD"))
	private void s1mtr$captureGeometry(
			ObjectArrayList<Box> floors,
			ObjectArrayList<Box> doorways,
			Object2ObjectOpenHashMap<PartCondition, ObjectArrayList<OptimizedModelWrapper.MaterialGroupWrapper>> materialGroupsForPartCondition,
			Object2ObjectOpenHashMap<PartCondition, ObjectArrayList<OptimizedModelWrapper.MaterialGroupWrapper>> materialGroupsForPartConditionDoorsClosed,
			Object2ObjectOpenHashMap<PartCondition, ObjectArrayList<OptimizedModelWrapper.ObjModelWrapper>> objModelsForPartCondition,
			Object2ObjectOpenHashMap<PartCondition, ObjectArrayList<OptimizedModelWrapper.ObjModelWrapper>> objModelsForPartConditionDoorsClosed,
			CallbackInfo ci
	) {
		ModelGeometryService.s1mtr$captureFromDvm((DynamicVehicleModel) (Object) this);
	}
}
