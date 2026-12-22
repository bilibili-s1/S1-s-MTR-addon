package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.util.math.MatrixStack;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 暴露 MTR GraphicsHolder 的渲染矩阵栈，供贴图平面采样读取累计变换。 */
@Mixin(GraphicsHolder.class)
public interface GraphicsHolderAccessor {

	@Accessor("matrixStack")
	MatrixStack s1mtr$getMatrixStack();

	/** 当前矩阵栈 push 深度（push +1 / pop -1），用于配对延迟渲染锚点上下文。 */
	@Accessor("matrixPushes")
	int s1mtr$getMatrixPushes();
}
