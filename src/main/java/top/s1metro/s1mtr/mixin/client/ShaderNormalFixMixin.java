package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.render.shader.PatchingResourceProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 修正 MTR 自定义 shader 的法线变换。
 * <p>
 * MTR 在 patch 原版实体 shader 时把法线写成
 * {@code normalize(mat3(ModelViewMat * ModelMat) * Normal)}。
 * 该写法只在模型矩阵为正交矩阵（纯旋转 + 均匀缩放）时才正确；
 * 一旦模型资源带非均匀缩放，法线方向会被拉伸扭曲，导致部分角度下异常变暗。
 * <p>
 * 正确做法是用逆转置矩阵变换法线。这里在 patch 字符串返回前做一次替换，
 * 对均匀缩放的模型结果不变（normalize 会消掉标量差），对非均匀缩放的模型则修正明暗。
 * <p>
 * 1.20.1 / 1.20.4 的 patch 源码逐字节一致，此修复同时适用于两个版本。
 */
@Mixin(PatchingResourceProvider.class)
public class ShaderNormalFixMixin {

	@Inject(
			method = "patchVertexShaderSource(Ljava/lang/String;)Ljava/lang/String;",
			at = @At("RETURN"),
			cancellable = true
	)
	private static void s1mtr$fixNormalTransform(String source, CallbackInfoReturnable<String> cir) {
		String patched = cir.getReturnValue();
		if (patched == null) {
			return;
		}

		// 法线逆转置：修正非均匀缩放下的明暗扭曲。
		final String from = "mat3(ModelViewMat * ModelMat) * Normal";
		final String to = "transpose(inverse(mat3(ModelViewMat * ModelMat))) * Normal";
		if (patched.contains(from)) {
			cir.setReturnValue(patched.replace(from, to));
		}
	}
}
