package top.s1metro.s1mtr.mixin.client;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.resource.ModelPropertiesPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 暴露 ModelPropertiesPart 的内部部件列表，用于 4 档 part 级包围盒中心计算。 */
@Mixin(ModelPropertiesPart.class)
public interface ModelPropertiesPartAccessor {

	@Accessor("partDetailsList")
	ObjectArrayList<?> s1mtr$getPartDetailsList();
}
