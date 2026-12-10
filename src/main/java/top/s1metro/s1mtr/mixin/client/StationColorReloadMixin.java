package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.Vec3d;
import org.mtr.core.serializer.JsonReader;
import org.mtr.mod.packet.PacketRequestData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 修复传送后 MTR 可变颜色方块（{@code STATION_COLOR_*}）显示灰色的问题。
 * <p>
 * MTR 通过方块 tint provider 在区块网格构建时把站台颜色烘焙进顶点色。
 * 传送后新区块会在站点数据响应到达之前完成网格构建，此时 findStation 返回 null，
 * 顶点色被烘焙成默认灰色 0x7F7F7F；数据到达后 MTR 不会重建区块网格，灰色一直保留。
 * 按 F3+A 等效于 {@link net.minecraft.client.render.WorldRenderer#reload()}，能重新烘焙出正确颜色。
 * <p>
 * 这里在站点数据响应 ({@code PacketRequestData.runClientInbound}) 的尾部，
 * 仅当检测到玩家位置发生传送级突变时触发一次 reload，避免正常游玩中反复重建区块。
 */
@Mixin(PacketRequestData.class)
public class StationColorReloadMixin {

	private static boolean s1mtr$hasLastPos = false;
	private static double s1mtr$lastX;
	private static double s1mtr$lastY;
	private static double s1mtr$lastZ;

	/** 传送判定阈值（格）：单帧移动超过此距离视为传送。 */
	private static final double TELEPORT_DIST_SQ = 32.0 * 32.0;

	@Inject(method = "runClientInbound(Lorg/mtr/core/serializer/JsonReader;)V", at = @At("TAIL"))
	private static void s1mtr$rebuildChunkColors(JsonReader reader, CallbackInfo ci) {
		final MinecraftClient client = MinecraftClient.getInstance();
		if (client == null) {
			return;
		}

		final ClientPlayerEntity player = client.player;
		if (player == null) {
			s1mtr$hasLastPos = false;
			return;
		}

		final Vec3d pos = player.getPos();
		final boolean teleported = !s1mtr$hasLastPos
				|| s1mtr$distSq(pos.x, pos.y, pos.z, s1mtr$lastX, s1mtr$lastY, s1mtr$lastZ) > TELEPORT_DIST_SQ;
		s1mtr$lastX = pos.x;
		s1mtr$lastY = pos.y;
		s1mtr$lastZ = pos.z;
		s1mtr$hasLastPos = true;

		if (!teleported) {
			return;
		}

		// 数据已写入（runClientInbound 尾部），此时重建区块网格即可烘焙出正确颜色。
		client.execute(() -> {
			if (client.world != null && client.worldRenderer != null) {
				client.worldRenderer.reload();
			}
		});
	}

	private static double s1mtr$distSq(double x1, double y1, double z1,
									   double x2, double y2, double z2) {
		final double dx = x1 - x2;
		final double dy = y1 - y2;
		final double dz = z1 - z2;
		return dx * dx + dy * dy + dz * dz;
	}
}
