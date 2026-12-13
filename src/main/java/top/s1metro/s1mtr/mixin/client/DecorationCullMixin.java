package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import org.mtr.mapping.mapper.BlockEntityExtension;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.S1mtrBlockTags;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * MTR 装饰物件（信号机、站牌、站名、显示屏等方块实体）遮挡剔除。
 * <p>
 * 所有 MTR 装饰渲染统一经 {@code org.mtr.mapping.mapper.BlockEntityRenderer.render} 的
 * final 方法进入，在此按方块实体做视锥 + 遮挡判定，5 tick 延迟避免闪现。
 * <p>
 * 按渲染内容分两类处理：
 * <ul>
 *   <li><b>文字/贴图类</b>（站名、PIDS、铁路牌、路线牌、时钟）：字形与贴图平面常常伸出
 *       方块包围盒，单点或包围盒判定都可能把屏幕边缘仍可见的文字整体剔除，表现为
 *       “站名突然出现”。这类不做剔除，交给原版渲染距离与视锥。</li>
 *   <li><b>标签豁免</b>：带 {@code s1mtraddon:no_ray_occlusion} 标签的方块（屏蔽门、
 *       玻璃护栏、站牌等）不参与剔除，与渲染器类名分流互补，避免遗漏。</li>
 *   <li><b>模型类</b>（信号机、电梯面板/按钮、发车钥匙机等其余装饰方块）：
 *       用方块包围盒的 8 角 + 正中央共 9 点判定，避免模型外沿伸出中心点时被误剔除。</li>
 * </ul>
 */
@Mixin(org.mtr.mapping.mapper.BlockEntityRenderer.class)
public abstract class DecorationCullMixin {

	/** 文字/贴图类渲染器简单类名（MTR 站名、显示屏、各种牌子、时钟），不做剔除。 */
	private static boolean s1mtr$isTextOverlayRenderer(Object renderer) {
		String name = renderer.getClass().getName();
		return name.contains("RenderStationName")
				|| name.contains("RenderPIDS")
				|| name.contains("RenderRailwaySign")
				|| name.contains("RenderRouteSign")
				|| name.contains("RenderRouteBase")
				|| name.contains("RenderClock")
				|| name.contains("RenderPSD")
				|| name.contains("RenderAPG");
	}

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
		// 文字/贴图类不剔除：渲染范围与方块包围盒不对应，剔除会造成站名/显示屏突然消失。
		if (s1mtr$isTextOverlayRenderer(this)) {
			return;
		}
		BlockPos pos = blockEntity.getPos();
		if (pos == null) {
			return;
		}
		// 屏蔽门/站牌等特殊方块不参与剔除：这类方块用不透明模型承载文字或动态贴图，
		// 由标签统一标记，命中后直接放行，避免与渲染器类名分流产生遗漏。
		MinecraftClient client = MinecraftClient.getInstance();
		if (client.world != null && client.world.getBlockState(pos).isIn(S1mtrBlockTags.NO_RAY_OCCLUSION)) {
			return;
		}
		// 模型类：方块包围盒 8 角 + 中心，任一点可见即保留。
		boolean visible = TrainCullingService.get().s1mtr$isWorldBoxVisible(
				pos.getX(), pos.getY(), pos.getZ(),
				pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0);
		long key = TrainCullingService.s1mtr$packBlockPos(pos.getX(), pos.getY(), pos.getZ());
		if (TrainCullingService.get().s1mtr$shouldCullStatic(key, visible)) {
			ci.cancel();
		}
	}
}
