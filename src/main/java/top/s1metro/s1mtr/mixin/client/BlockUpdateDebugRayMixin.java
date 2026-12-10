package top.s1metro.s1mtr.mixin.client;

import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * 订阅客户端方块更新以实时重算冻结调试射线。
 * <p>
 * 注入 {@link World#setBlockState(BlockPos, BlockState, int, int)} 的 RETURN：
 * 该方法返回 true 表示方块状态确实发生变化。单方块更新（handleBlockUpdate）与
 * 区块增量更新（ChunkDeltaUpdateS2CPacket）最终都会走到这里，因此可覆盖挖/放方块场景。
 */
@Mixin(World.class)
public abstract class BlockUpdateDebugRayMixin {

	@Inject(method = "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z",
			at = @At("RETURN"))
	private void s1mtr$onBlockStateChanged(BlockPos pos, BlockState state, int flags, int maxUpdateDepth,
										   CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue()) {
			TrainCullingService.get().s1mtr$onBlockChanged(pos);
		}
	}
}
