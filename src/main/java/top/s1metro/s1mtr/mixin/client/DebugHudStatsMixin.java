package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.gui.hud.DebugHud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.s1metro.s1mtr.service.TrainCullingService;

import java.util.List;

/**
 * 在 F3 调试信息左侧追加一行，显示本帧列车组件数与三角面数，用于确认遮挡剔除是否生效。
 * 两个目标版本（1.20.1 / 1.20.4）的 DebugHud.getLeftText() 签名一致。
 */
@Mixin(DebugHud.class)
public abstract class DebugHudStatsMixin {

	@Inject(method = "getLeftText()Ljava/util/List;", at = @At("RETURN"))
	private void s1mtr$appendRenderStats(CallbackInfoReturnable<List<String>> cir) {
		List<String> text = cir.getReturnValue();
		if (text != null) {
			text.add(TrainCullingService.get().s1mtr$getRenderStatsText());
		}
	}
}
