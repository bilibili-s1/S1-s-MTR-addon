package top.s1metro.s1mtr.mixin.client;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.resource.VehicleModel;
import org.mtr.mod.resource.VehicleResource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 暴露 VehicleResource.getAllModels，供剔除拿到该 carNumber/totalCars 的完整模型列表。 */
@Mixin(VehicleResource.class)
public interface VehicleResourceAccessor {

	@Invoker("getAllModels")
	ObjectArrayList<VehicleModel> s1mtr$getAllModels(int carNumber, int totalCars);
}
