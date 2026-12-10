package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import org.mtr.mapping.mapper.BlockEntityExtension;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * MTR 装饰物件（信号机、站牌等方块实体）遮挡剔除。
 * <p>
 * 所有 MTR 装饰渲染统一经 {@code org.mtr.mapping.mapper.BlockEntityRenderer.render} 的
 * final 方法进入，在此按方块实体世界坐标做视锥 + 遮挡判定，5 tick 延迟避免闪现。
 */
@Mixin(org.mtr.mapping.mapper.BlockEntityRenderer.class)
public abstract class DecorationCullMixin {

	@Inject(
			method = "render(Lorg/mtr/mapping/mapper/BlockEntityExtension;FLnet/minecraft/client/util/math/MatrixStack;"
					+ "Lnet/minecraft/client/render/VertexConsumerProvider;II)V",
			at = @At("HEAD"),
			cancellable = true
	)
	private void s1mtr$cullDecoration(
			BlockEntityExtension blockEntity, float tickDelta, MatrixStack matrices,
			VertexConsumerProvider vertexConsumers, int light, int overlay, CallbackInfo ci
	) {
		if (!S1mtrConfig.trainCullingEnabled() || blockEntity == null) {
			return;
		}
		BlockPos pos = blockEntity.getPos();
		if (pos == null) {
			return;
		}
		double cx = pos.getX() + 0.5;
		double cy = pos.getY() + 0.5;
		double cz = pos.getZ() + 0.5;
		boolean visible = TrainCullingService.get().s1mtr$isWorldPointVisible(cx, cy, cz);
		long key = TrainCullingService.s1mtr$packBlockPos(pos.getX(), pos.getY(), pos.getZ());
		if (TrainCullingService.get().s1mtr$shouldCullStatic(key, visible)) {
			ci.cancel();
		}
	}
}
