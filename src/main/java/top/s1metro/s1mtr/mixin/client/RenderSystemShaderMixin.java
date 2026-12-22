package top.s1metro.s1mtr.mixin.client;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.gl.ShaderProgram;
import net.minecraft.client.render.VertexFormat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.client.render.DepthGrayShaderService;

import java.util.function.Supplier;

/**
 * 0 档 + 灰度深度：把当前原版地形着色器程序替换为资源包里的灰度深度核心着色器。
 * <p>
 * 原版在每次切换渲染阶段时通过 {@code RenderSystem.setShader(Supplier)} 绑定着色器；
 * 此处在该入口判断：若处于「0 档 + 灰度深度」且目标为地形程序（solid/cutout/translucent 等），
 * 则改为加载并绑定资源包内的 {@code s1mtr_depth_gray} 程序（调用二次 setShader 时
 * 替换程序名不在原版地形集合中，不会再被拦截，由原版逻辑写入字段）。
 */
@Mixin(RenderSystem.class)
public abstract class RenderSystemShaderMixin {

	@Inject(method = "setShader(Ljava/util/function/Supplier;)V", at = @At("HEAD"), cancellable = true)
	private static void s1mtr$applyDepthGrayShader(Supplier<ShaderProgram> supplier, CallbackInfo ci) {
		if (supplier == null || !DepthGrayShaderService.s1mtr$active()) {
			return;
		}
		final ShaderProgram original = supplier.get();
		if (!DepthGrayShaderService.s1mtr$shouldReplace(original)) {
			return;
		}
		final VertexFormat format = original.getFormat();
		final ShaderProgram replacement = DepthGrayShaderService.s1mtr$get(format);
		if (replacement == null) {
			return;
		}
		RenderSystem.setShader(() -> replacement);
		ci.cancel();
	}
}
