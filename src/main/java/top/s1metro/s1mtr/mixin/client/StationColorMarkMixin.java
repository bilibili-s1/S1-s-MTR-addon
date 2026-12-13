package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import org.mtr.mapping.holder.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.s1metro.s1mtr.client.StationColorRefresh;

/**
 * 标记网格构建期间被烘焙成默认灰色的车站颜色方块。
 * <p>
 * {@code InitClient.getStationColor} 在区块网格构建（ChunkBuilder 工作线程）时被
 * 调用，查不到车站数据时返回 {@code 0x7F7F7F} 灰色。此处拦截该返回值，把灰色位置
 * 记入 {@link StationColorRefresh}；数据响应到达后由其验证并只重刷确认过期的
 * section（详见 {@link StationColorRefresh}）。
 */
@Mixin(org.mtr.mod.InitClient.class)
public class StationColorMarkMixin {

	@Inject(
			method = "getStationColor(Lorg/mtr/mapping/holder/BlockPos;)I",
			at = @At("RETURN")
	)
	private static void s1mtr$markGraySection(
			BlockPos pos, CallbackInfoReturnable<Integer> cir
	) {
		if (cir.getReturnValue() != StationColorRefresh.GRAY_COLOR || pos == null) {
			return;
		}
		final MinecraftClient client = MinecraftClient.getInstance();
		final ClientWorld world = client.world;
		if (world != null) {
			StationColorRefresh.markGray(pos.data, world);
		}
	}
}
