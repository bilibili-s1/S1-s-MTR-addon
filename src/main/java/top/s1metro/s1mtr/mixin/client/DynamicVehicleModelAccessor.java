package top.s1metro.s1mtr.mixin.client;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.mod.render.DynamicVehicleModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 暴露 DynamicVehicleModel 的 OBJ 模型表，供装饰物件（EyeCandy）剔除分析实际几何。
 * 字段类型是嵌套泛型 Map，这里用通配符返回（擦除后描述符一致）。
 */
@Mixin(DynamicVehicleModel.class)
public interface DynamicVehicleModelAccessor {

	@Accessor("objModelsForPartConditionAndRenderStage")
	Object2ObjectOpenHashMap<?, ?> s1mtr$getObjModels();

	@Accessor("objModelsForPartConditionAndRenderStageDoorsClosed")
	Object2ObjectOpenHashMap<?, ?> s1mtr$getObjModelsDoorsClosed();

	@Accessor("materialGroupsForPartConditionAndRenderStage")
	Object2ObjectOpenHashMap<?, ?> s1mtr$getMaterialGroups();

	@Accessor("materialGroupsForPartConditionAndRenderStageDoorsClosed")
	Object2ObjectOpenHashMap<?, ?> s1mtr$getMaterialGroupsDoorsClosed();
}
