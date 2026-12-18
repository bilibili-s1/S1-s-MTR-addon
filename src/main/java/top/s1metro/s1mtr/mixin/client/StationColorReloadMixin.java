package top.s1metro.s1mtr.mixin.client;

import org.mtr.core.serializer.JsonReader;
import org.mtr.mod.packet.PacketRequestData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.client.StationColorRefresh;

/**
 * 修复传送/进站后 MTR 可变颜色方块（{@code STATION_COLOR_*}）显示灰色的问题。
 * <p>
 * MTR 通过 BlockColorProvider 在区块网格构建时把站台颜色烘焙进顶点色，
 * 传送后新区块会在站点数据响应到达之前完成网格构建，顶点色被烘焙成默认灰色，
 * 数据到达后 MTR 不会重建网格，灰色一直保留。
 * <p>
 * 这里仅在站点数据响应 ({@code PacketRequestData.runClientInbound}) 的尾部调用
 * {@link StationColorRefresh#onDataResponse()}：由它负责验证哪些方块是
 * 数据缺失期间被烘灰的，并只对确认过期的 section 做定向重建。
 */
@Mixin(PacketRequestData.class)
public class StationColorReloadMixin {

	@Inject(method = "runClientInbound(Lorg/mtr/core/serializer/JsonReader;)V", at = @At("TAIL"))
	private static void s1mtr$rebuildChunkColors(JsonReader reader, CallbackInfo ci) {
		StationColorRefresh.onDataResponse();
	}
}
