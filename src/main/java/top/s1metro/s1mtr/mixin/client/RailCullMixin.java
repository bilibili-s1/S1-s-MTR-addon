package top.s1metro.s1mtr.mixin.client;

import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.mod.render.RenderRails;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.mixin.RailSchemaAccessor;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * 轨道遮挡剔除。
 * <p>
 * 在 {@code renderWithinRenderDistance} 入口按轨道两端点 + 中点采样，任一点可见即保留整条轨道，
 * 三点全被遮挡时才剔除，避免长轨道被局部墙体误剔。5 tick 延迟防止闪现。
 */
@Mixin(RenderRails.class)
public abstract class RailCullMixin {

	/**
	 * 目标方法 {@code renderWithinRenderDistance} 的第二个参数是 {@code RenderRails} 的 private 嵌套类
	 * {@code RenderRailWithBlockPos}，源码中无法引用。
	 * <p>
	 * Mixin 要求 handler 的参数类型与目标方法逐字匹配（{@code CallbackInjector#checkDescriptor}
	 * 会比较参数个数与类型），写成 {@code Object} 或省略尾参数都会抛
	 * {@code InvalidInjectionException: Invalid descriptor}，导致 {@code RenderRails}
	 * 整个类变换失败、渲染链中断、列车不显示。
	 * <p>
	 * 解法：给该参数加 {@link Coerce}，声明为 {@code Object}。Mixin 允许
	 * {@code @Coerce Object} 匹配任意引用类型，从而在无法引用 private 嵌套类时仍能对齐签名。
	 */
	@Inject(
			method = "renderWithinRenderDistance(Lorg/mtr/core/data/Rail;Lorg/mtr/mod/render/RenderRails$RenderRailWithBlockPos;DFF)V",
			at = @At("HEAD"),
			cancellable = true
	)
	private static void s1mtr$cullRail(
			Rail rail, @Coerce Object renderRailWithBlockPos,
			double d, float f1, float f2, CallbackInfo ci
	) {
		if (!S1mtrConfig.trainCullingEnabled() || rail == null) {
			return;
		}
		RailSchemaAccessor accessor = (RailSchemaAccessor) (Object) rail;
		Position p1 = accessor.s1mtr$getPosition1();
		Position p2 = accessor.s1mtr$getPosition2();
		if (p1 == null || p2 == null) {
			return;
		}
		double x1 = p1.getX(), y1 = p1.getY(), z1 = p1.getZ();
		double x2 = p2.getX(), y2 = p2.getY(), z2 = p2.getZ();
		boolean visible = TrainCullingService.get().s1mtr$isWorldPointVisible(x1, y1, z1)
				|| TrainCullingService.get().s1mtr$isWorldPointVisible(x2, y2, z2)
				|| TrainCullingService.get().s1mtr$isWorldPointVisible(
						(x1 + x2) / 2.0, (y1 + y2) / 2.0, (z1 + z2) / 2.0);
		// key 用两端点坐标打包，避免依赖对象 identity
		// 翻转符号位与装饰方块的 key 区分，避免共用 staticOcclusion 时相互污染
		long key = (TrainCullingService.s1mtr$packBlockPos(
				(int) x1, (int) y1, (int) z1) ^ TrainCullingService.s1mtr$packBlockPos(
				(int) x2, (int) y2, (int) z2)) | Long.MIN_VALUE;
		if (TrainCullingService.get().s1mtr$shouldCullStatic(key, visible)) {
			ci.cancel();
		}
	}
}
