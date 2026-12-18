package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.render.Camera;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.util.math.MatrixStack;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.DepthCullingService;

/**
 * 高性能剔除（BETA）的深度捕获点。
 * <p>
 * 在 {@code WorldRenderer.render} 的地形 pass 结束、实体 pass 开始
 * （首次调用 {@code ClientWorld.getEntities()} 处）注入：此刻主帧缓冲的深度
 * 已包含全部不透明/镂空地形，且实体、半透明层尚未渲染。
 * 将主帧缓冲深度 blit 到低分离屏目标（纯 GPU、不输出到屏幕），
 * 供 {@link DepthCullingService} 做列车遮挡判定。
 */
@Mixin(WorldRenderer.class)
public abstract class WorldRendererDepthBlitMixin {

	@Inject(
			method = "render(Lnet/minecraft/client/util/math/MatrixStack;FJZLnet/minecraft/client/render/Camera;Lnet/minecraft/client/render/GameRenderer;Lnet/minecraft/client/render/LightmapTextureManager;Lorg/joml/Matrix4f;)V",
			at = @At(
					value = "INVOKE",
					target = "Lnet/minecraft/client/world/ClientWorld;getEntities()Ljava/lang/Iterable;",
					ordinal = 0
			)
	)
	private void s1mtr$blitTerrainDepth(
			MatrixStack matrices, float tickDelta, long limitTime, boolean renderBlockOutline,
			Camera camera, GameRenderer gameRenderer, LightmapTextureManager lightmap,
			Matrix4f projectionMatrix, CallbackInfo ci
	) {
		DepthCullingService.get().s1mtr$beginFrame(camera, projectionMatrix);
	}
}
