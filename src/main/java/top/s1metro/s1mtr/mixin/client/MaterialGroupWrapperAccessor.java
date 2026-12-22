package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.mapper.OptimizedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 暴露 MaterialGroupWrapper 内部 MaterialGroup，供真实渲染顶点捕获。 */
@Mixin(targets = "org.mtr.mod.resource.OptimizedModelWrapper$MaterialGroupWrapper")
public interface MaterialGroupWrapperAccessor {

	@Accessor("materialGroup")
	OptimizedModel.MaterialGroup s1mtr$getMaterialGroup();
}
