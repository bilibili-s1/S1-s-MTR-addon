package top.s1metro.s1mtr.mixin.client;

import org.mtr.mod.render.PositionAndRotation;
import org.mtr.mod.render.RenderVehicles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * 车厢连接处（风挡/护栏）剔除。
 * <p>
 * 连接处走 {@code RenderVehicles.renderConnection} 独立绘制路径，不被车身/部件/转向架
 * 三条剔除 Mixin 覆盖。连接点在两节车厢之间，只有前后两节本帧都被剔除时才取消绘制，
 * 单节被剔除时保留连接处，避免出现悬空断口。
 */
@Mixin(RenderVehicles.class)
public abstract class ConnectionCullMixin {

	@Inject(
			method = "renderConnection(ZZZLorg/mtr/mod/render/RenderVehicles$PreviousConnectionPositions;"
					+ "Lorg/mtr/mapping/holder/Identifier;Lorg/mtr/mapping/holder/Identifier;"
					+ "Lorg/mtr/mapping/holder/Identifier;Lorg/mtr/mapping/holder/Identifier;"
					+ "Lorg/mtr/mapping/holder/Identifier;Lorg/mtr/mapping/holder/Identifier;"
					+ "Lorg/mtr/mod/render/PositionAndRotation;ZDDDDDDZ)V",
			at = @At("HEAD"),
			cancellable = true
	)
	private static void s1mtr$cullConnection(
			boolean hasBarrier1, boolean hasBarrier2, boolean isGangway,
			RenderVehicles.PreviousConnectionPositions previousPositions,
			org.mtr.mapping.holder.Identifier t1, org.mtr.mapping.holder.Identifier t2,
			org.mtr.mapping.holder.Identifier t3, org.mtr.mapping.holder.Identifier t4,
			org.mtr.mapping.holder.Identifier t5, org.mtr.mapping.holder.Identifier t6,
			PositionAndRotation positionAndRotation, boolean isFinal,
			double length, double width, double height, double yOffset, double zOffset, double percentage,
			boolean onRoute, CallbackInfo ci
	) {
		if (positionAndRotation == null || positionAndRotation.position == null) {
			return;
		}
		org.mtr.core.tool.Vector pos = positionAndRotation.position;
		// 深度模式（0 档 + 灰度深度图）：MTR 连接器也随物件全时剔除
		if (S1mtrConfig.debugWorldHideMode()
				|| TrainCullingService.get().s1mtr$shouldCullConnection(pos.x(), pos.z())) {
			ci.cancel();
		}
	}
}
