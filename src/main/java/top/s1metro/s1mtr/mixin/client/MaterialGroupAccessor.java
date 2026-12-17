package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.render.batch.MaterialProperties;
import org.mtr.mapping.render.vertex.CapturingVertexConsumer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import java.util.function.Consumer;

/** 暴露 OptimizedModel.MaterialGroup 的材质属性与 consumer 列表，供重放捕获真实顶点。 */
@Mixin(targets = "org.mtr.mapping.mapper.OptimizedModel$MaterialGroup")
public interface MaterialGroupAccessor {

	@Accessor("materialProperties")
	MaterialProperties s1mtr$getMaterialProperties();

	@Accessor("modelPartConsumers")
	List<Consumer<CapturingVertexConsumer>> s1mtr$getModelPartConsumers();
}
