package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.render.model.RawModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 暴露 OptimizedModel.ObjModel 的 RawModel（渲染用的最终顶点网格，已含资源变换与
 * addObjModelPosition 平移/翻转），装饰物件的 OBJ 几何分析据此求真实局部包围盒。
 */
@Mixin(targets = "org.mtr.mapping.mapper.OptimizedModel$ObjModel")
public interface ObjModelAccessor {

	@Accessor("rawModel")
	RawModel s1mtr$getRawModel();
}
