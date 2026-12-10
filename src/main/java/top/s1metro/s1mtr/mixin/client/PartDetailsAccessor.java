package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.holder.Box;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 暴露 PartDetails 的包围盒，用于 4 档 part 级包围盒中心计算。 */
@Mixin(targets = "org.mtr.mod.resource.ModelPropertiesPart$PartDetails")
public interface PartDetailsAccessor {

	@Accessor("box")
	Box s1mtr$getBox();
}
