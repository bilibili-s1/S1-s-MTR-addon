package top.s1metro.s1mtr.mixin.client;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.resource.ModelPropertiesPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 暴露 ModelProperties 的部件列表，供剔除取真实模型包围盒（不再用估算车厢盒）。 */
@Mixin(targets = "org.mtr.mod.generated.resource.ModelPropertiesSchema")
public interface ModelPropertiesAccessor {

	@Accessor("parts")
	ObjectArrayList<ModelPropertiesPart> s1mtr$getParts();
}
