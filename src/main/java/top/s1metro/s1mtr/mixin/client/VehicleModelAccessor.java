package top.s1metro.s1mtr.mixin.client;

import org.mtr.mod.render.DynamicVehicleModel;
import org.mtr.mod.resource.CachedResource;
import org.mtr.mod.resource.VehicleModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 暴露 VehicleModel 的模型缓存，供剔除按车厢取全部真实模型时不漏模型/不误用未加载模型。 */
@Mixin(VehicleModel.class)
public interface VehicleModelAccessor {

	@Accessor("cachedModel")
	CachedResource<DynamicVehicleModel> s1mtr$getCachedModel();
}
