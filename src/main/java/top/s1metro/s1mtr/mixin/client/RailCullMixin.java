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
 * 角点距中轴 1.25 格，整体抬升 0.5 格，位置取轨道自身定义参数）独立做视锥 + 遮挡判定，
 * 并经时间滞回（遮挡 250ms 才隐藏、可见即时恢复）使一条长轨道能逐段消失/出现。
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

	/**
	 * 登记轨道段的真实渲染盒供 HUD 线框显示：
	 * 后端两点 (d1,d2)/(d3,d4) 与前端两点 (d5,d6)/(d7,d8)，各自按 d9/d10 高度上下各扩 0.1 格，
	 * 共 8 角。线框随之显示每段模型的实际走向与高度，而非方块 AABB。
	 */
	private static void s1mtr$registerRailDebugBox(
			BlockPos pos, double d1, double d2, double d3, double d4,
			double d5, double d6, double d7, double d8, double d9, double d10, boolean culled
	) {
		if (!S1mtrConfig.debugGeometryEnabled()) {
			return;
		}
		// 轨道模型有实体高度（道砟/桥面/侧线高架），框必须覆盖判定用的 AABB 高度，
		// 否则框看起来是一张薄片，与实际剔除范围不一致。横向同样按判定余量外扩。
		final double pad = TrainCullingService.RAIL_BOX_SIDE;
		final double minX = Math.min(Math.min(d1, d3), Math.min(d5, d7)) - pad;
		final double maxX = Math.max(Math.max(d1, d3), Math.max(d5, d7)) + pad;
		final double minZ = Math.min(Math.min(d2, d4), Math.min(d6, d8)) - pad;
		final double maxZ = Math.max(Math.max(d2, d4), Math.max(d6, d8)) + pad;
		final double minY = Math.min(d9, d10) - TrainCullingService.RAIL_BOX_DOWN;
		final double maxY = Math.max(d9, d10) + TrainCullingService.RAIL_BOX_UP;
		double[][] corners = new double[][] {
				{minX, minY, minZ}, {maxX, minY, minZ}, {minX, maxY, minZ}, {maxX, maxY, minZ},
				{minX, minY, maxZ}, {maxX, minY, maxZ}, {minX, maxY, maxZ}, {maxX, maxY, maxZ}
		};
		// 只有 3/4 档轨道才在 HUD 标文字；0/1/2 档传空标签，省掉逐段字符串拼接
		final String label = S1mtrConfig.debugPrecision() >= 3
				? "rail " + pos.getX() + "," + pos.getY() + "," + pos.getZ() : "";
		TrainCullingService.get().s1mtr$addDebugBox(corners, label, culled, true);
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
		boolean culled = false;
		if (S1mtrConfig.debugWorldHideMode() && blockPos != null) {
			// 深度模式（0 档 + 灰度深度图）：轨道段全时剔除（只留世界空间线框），仍登记真实渲染盒供 DebugLineRenderer 绘制
			culled = true;
			render = false;
			s1mtr$registerRailDebugBox(blockPos, d1, d2, d3, d4, d5, d6, d7, d8, d9, d10, true);
		} else if (S1mtrConfig.trainCullingEnabled() && blockPos != null) {
			// MTR 传入的 10 个 double 即轨道段模型的几何定义：
			//   (d1,d2)/(d3,d4) = 后端两侧角点，(d5,d6)/(d7,d8) = 前端两侧角点，
			//   d9 = 后端高度，d10 = 前端高度（MTR 自身中心 = ((d1+d5)/2,(d9+d10)/2,(d2+d6)/2)）。
			// 判定用两端中轴点沿横向 ±1.25 格的 4 角 + 段正中央，共 5 点。
			culled = TrainCullingService.get().s1mtr$shouldCullRailSegment(
					TrainCullingService.s1mtr$packBlockPos(blockPos.getX(), blockPos.getY(), blockPos.getZ()),
					d1, d2, d3, d4, d5, d6, d7, d8, d9, d10);
			render = !culled;
			// 调试线框：用这 10 个参数直接构造轨道段的真实渲染包围盒（首尾 8 角），
			// 与剔除用的采样点同源，线框画的就是"实际参与判定的那段模型"；剔除结果随盒传递统一着色。
			s1mtr$registerRailDebugBox(blockPos, d1, d2, d3, d4, d5, d6, d7, d8, d9, d10, culled);
		} else if (S1mtrConfig.debugWorldMode() && blockPos != null) {
			// 0 档非深度模式且剔除关闭：照常渲染轨道，只登记真实渲染盒供世界空间绿色线框绘制
			s1mtr$registerRailDebugBox(blockPos, d1, d2, d3, d4, d5, d6, d7, d8, d9, d10, false);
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
