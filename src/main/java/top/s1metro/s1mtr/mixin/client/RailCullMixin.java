package top.s1metro.s1mtr.mixin.client;

import org.mtr.mapping.holder.BlockPos;
import org.mtr.mod.render.RenderRails;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

import java.lang.reflect.Method;

/**
 * 轨道分段遮挡剔除。
 * <p>
 * MTR 把一条 Rail 沿长度按 blockPos 拆成多段模型，每段各调用一次
 * {@code RenderRailWithBlockPos.renderRail(BlockPos, double×10)}。原先的剔除挂在
 * {@code renderWithinRenderDistance} 入口、按整条轨道判定，导致整条一起消失/出现（突然弹出）。
 * 本 mixin 改为在每段渲染调用处拦截，按该段模型的 5 个采样点（两端 4 角 + 正中央，
 * 角点距中轴 1.25 格，位置取轨道自身定义参数）独立做视锥 + 遮挡判定并独立累计 5 tick，
 * 使一条长轨道能逐段消失/出现。
 * <p>
 * 注入点选中 {@code lambda$renderWithinRenderDistance$22} 内的接口调用：该接口方法签名
 * （{@code renderRail:(BlockPos;DDDDDDDDDD)V}）与外层 lambda 方法名在 1.20.1 / 1.20.4
 * 两版本完全一致，只有外层 lambda 的参数表不同（15 vs 14 参数），因此用 {@code @Redirect}
 * 按被调用方法的稳定签名匹配，避开外层签名差异。
 */
@Mixin(RenderRails.class)
public abstract class RailCullMixin {

	private static Method s1mtr$renderRailMethod;

	/** 反射定位被重定向的接口方法，用于可见时回调原渲染。只解析一次。 */
	private static Method s1mtr$resolveRenderRail(Object owner) {
		if (s1mtr$renderRailMethod == null) {
			try {
				Class<?> iface = Class.forName("org.mtr.mod.render.RenderRails$RenderRailWithBlockPos");
				for (Method method : iface.getMethods()) {
					if (method.getName().equals("renderRail") && method.getParameterCount() == 11) {
						method.setAccessible(true);
						s1mtr$renderRailMethod = method;
						break;
					}
				}
			} catch (Throwable ignored) {
			}
		}
		return s1mtr$renderRailMethod;
	}

	@Redirect(
			method = "lambda$renderWithinRenderDistance$22",
			at = @At(
					value = "INVOKE",
					target = "Lorg/mtr/mod/render/RenderRails$RenderRailWithBlockPos;renderRail (Lorg/mtr/mapping/holder/BlockPos;DDDDDDDDDD)V"
			)
	)
	private static void s1mtr$railSegmentGate(
			@Coerce Object renderRailWithBlockPos, BlockPos blockPos,
			double d1, double d2, double d3, double d4, double d5,
			double d6, double d7, double d8, double d9, double d10
	) {
		boolean render = true;
		if (S1mtrConfig.trainCullingEnabled() && blockPos != null) {
			// MTR 传入的 10 个 double 即轨道段模型的几何定义：
			//   (d1,d2)/(d3,d4) = 后端两侧角点，(d5,d6)/(d7,d8) = 前端两侧角点，
			//   d9 = 后端高度，d10 = 前端高度（MTR 自身中心 = ((d1+d5)/2,(d9+d10)/2,(d2+d6)/2)）。
			// 判定用两端中轴点沿横向 ±1.25 格的 4 角 + 段正中央，共 5 点。
			render = !TrainCullingService.get().s1mtr$shouldCullRailSegment(
					TrainCullingService.s1mtr$packBlockPos(blockPos.getX(), blockPos.getY(), blockPos.getZ()),
					d1, d2, d3, d4, d5, d6, d7, d8, d9, d10);
		}
		if (!render) {
			return;
		}
		Method method = s1mtr$resolveRenderRail(renderRailWithBlockPos);
		if (method != null) {
			try {
				method.invoke(renderRailWithBlockPos, blockPos,
						d1, d2, d3, d4, d5, d6, d7, d8, d9, d10);
			} catch (ReflectiveOperationException ignored) {
			}
		}
	}
}
