package top.s1metro.s1mtr.client.render;

import net.minecraft.util.math.BlockPos;
import org.mtr.mapping.holder.BlockState;
import org.mtr.mapping.holder.Direction;
import org.mtr.mapping.holder.World;
import org.mtr.mapping.mapper.BlockEntityExtension;
import org.mtr.mapping.mapper.DirectionHelper;
import org.mtr.mapping.mapper.WorldHelper;
import org.mtr.mod.block.BlockClock;
import org.mtr.mod.block.BlockPSDTop;
import org.mtr.mod.block.BlockSignalBase;
import org.mtr.mod.block.BlockSignalSemaphoreBase;
import org.mtr.mod.block.IBlock;

/**
 * 装饰方块「可动部件」与「屏蔽门高转角」的实时世界判定盒。
 * <p>
 * 装饰方块本体（静态方块模型）由原版区块剔除负责，不参与本模组剔除；真正需要跟随动画判定的是
 * 方块实体渲染器里的可动部件：
 * <ul>
 *   <li>{@code RenderSignalSemaphore}：臂板信号机转臂（随 {@code angle1/angle2} 绕轴旋转，双面各一）；</li>
 *   <li>{@code RenderClock}：时钟时针/分针（绕盘面旋转，正反两面）；</li>
 *   <li>{@code RenderDriverKeyDispenser}：发车钥匙机旋转钥匙/箭头（朝向玩家的公告板）。</li>
 * </ul>
 * PSD（屏蔽门/安全门/电梯门/APG 玻璃/普通顶盖）除玻璃尾端的高转角（3 格高整箱）外，一律不参与
 * 本模组剔除；高转角盒覆盖幕墙尾端 2 格 + 顶盖 1 格，并水平外扩包含 MTR 画的弧形端盖。
 * <p>
 * 盒坐标按 MTR 对应渲染器里的 {@code StoredMatrixTransformations} 与模型局部坐标逐角变换求得，
 * 与真实渲染位置同口径；每帧按当前动画状态重算（无缓存，避免臂板/指针运动后框滞后）。
 */
public final class DecorationMovableGeometry {

	/** 渲染器类型：非可动部件 / 臂板信号机 / 时钟 / 钥匙机 / 屏蔽门高转角。 */
	public static final int KIND_NONE = 0;
	public static final int KIND_SEMAPHORE = 2;
	public static final int KIND_CLOCK = 3;
	public static final int KIND_KEY_DISPENSER = 4;
	/** RenderPSDTop：仅玻璃尾端高转角返回一个 3 格高整箱，其余返回 null（不参与剔除）。 */
	public static final int KIND_PSD_TOP = 5;

	/** 渲染器本帧不绘制任何内容时返回的空盒哨兵。 */
	public static final double[] EMPTY = new double[0];
	public static final double[][] EMPTY_BOXES = new double[0][];

	private static final double EPS = 0.02;

	private DecorationMovableGeometry() {
	}

	/**
	 * 计算某装饰方块实体可动部件的世界 AABB。
	 *
	 * @return {@code null} 表示该渲染器没有专门的可动部件几何（走原有估算盒）；
	 *         {@link #EMPTY} 表示该方块实体本帧什么都不绘制（跳过剔除/线框）；
	 *         否则为 {@code {minX, minY, minZ, maxX, maxY, maxZ}}。
	 */
	public static double[] s1mtr$getMovableBox(BlockEntityExtension blockEntity, Object renderer, int kind) {
		if (kind == KIND_NONE) {
			return null;
		}
		try {
			switch (kind) {
				case KIND_SEMAPHORE:
					return s1mtr$semaphoreBox(blockEntity);
				case KIND_CLOCK:
					return s1mtr$clockBox(blockEntity);
				case KIND_KEY_DISPENSER:
					return s1mtr$keyDispenserBox(blockEntity);
				default:
					return null;
			}
		} catch (Throwable ignored) {
			return null;
		}
	}

	/**
	 * 计算某装饰方块实体需要参与可见性判定/线框显示的判定盒（可多个）。
	 *
	 * @return {@code null} 表示该渲染器没有专门几何（走原有估算盒）；
	 *         {@link #EMPTY_BOXES} 表示该方块实体本帧什么都不绘制（跳过剔除/线框）；
	 *         否则每个元素为 {@code {minX, minY, minZ, maxX, maxY, maxZ}}。
	 */
	public static double[][] s1mtr$getMovableBoxes(BlockEntityExtension blockEntity, Object renderer, int kind) {
		if (kind == KIND_NONE) {
			return null;
		}
		if (kind == KIND_PSD_TOP) {
			try {
				return s1mtr$psdTopBoxes(blockEntity);
			} catch (Throwable ignored) {
				return null;
			}
		}
		final double[] box = s1mtr$getMovableBox(blockEntity, renderer, kind);
		if (box == null) {
			return null;
		}
		return box.length == 0 ? EMPTY_BOXES : new double[][]{box};
	}

	/* ================= 臂板信号机 ================= */

	private static double[] s1mtr$semaphoreBox(BlockEntityExtension blockEntity) {
		if (!(blockEntity instanceof BlockSignalSemaphoreBase.BlockEntityBase semaphore)) {
			return null;
		}
		final BlockState state = blockEntity.getCachedState2();
		if (state == null) {
			return null;
		}
		final BlockPos pos = blockEntity.getPos();
		final double ax = pos.getX() + 0.5;
		final double ay = pos.getY();
		final double az = pos.getZ() + 0.5;
		final float baseAngle = BlockSignalBase.getAngle(state);
		final double[] box = initBox();
		final int sides = semaphore.isDoubleSided ? 2 : 1;
		for (int i = 0; i < sides; i++) {
			final double yaw = Math.toRadians(-(baseAngle + i * 180.0));
			final double cyaw = Math.cos(yaw);
			final double syaw = Math.sin(yaw);
			// 色灯指示片（白色平面，不旋转）：局部 x[-0.0625,0.0625] y[0.296875,0.453125] z=-0.190625
			for (int c = 0; c < 8; c++) {
				final double x = (c & 1) == 0 ? -0.0625 : 0.0625;
				final double y = (c & 2) == 0 ? 0.296875 : 0.453125;
				final double z = (c & 4) == 0 ? -0.195625 : -0.185625;
				expandYaw(box, ax, ay, az, cyaw, syaw, x, y, z);
			}
			// 臂板：先绕 Z 旋转 -(180 + angle)，再平移枢轴 (0.1875, 0.375, 0)，然后绕 Y
			final double angle = i == 0 ? semaphore.angle1 : semaphore.angle2;
			final double phi = Math.toRadians(-(180.0 + angle));
			final double cphi = Math.cos(phi);
			final double sphi = Math.sin(phi);
			for (int c = 0; c < 8; c++) {
				final double u = (c & 1) == 0 ? -0.705 : 0.295;
				final double v = (c & 2) == 0 ? -0.5 : 0.5;
				final double z = (c & 4) == 0 ? -0.19875 : -0.18875;
				final double px = u * cphi - v * sphi + 0.1875;
				final double py = u * sphi + v * cphi + 0.375;
				expandYaw(box, ax, ay, az, cyaw, syaw, px, py, z);
			}
		}
		return finishBox(box, EPS);
	}

	/* ================= 时钟指针 ================= */

	private static double[] s1mtr$clockBox(BlockEntityExtension blockEntity) {
		if (!(blockEntity instanceof BlockClock.BlockEntity)) {
			return null;
		}
		final BlockState state = blockEntity.getCachedState2();
		if (state == null) {
			return null;
		}
		final BlockPos pos = blockEntity.getPos();
		final boolean rotated = IBlock.getStatePropertySafe(state, BlockClock.FACING);
		final double ax = pos.getX() + 0.5;
		final double ay = pos.getY() + 0.3125;
		final double az = pos.getZ() + 0.5;
		final double yaw = rotated ? Math.PI * 0.5 : 0.0;
		final double cyaw = Math.cos(yaw);
		final double syaw = Math.sin(yaw);
		final World world = blockEntity.getWorld2();
		final double hourRotation;
		final double minuteRotation;
		if (world != null) {
			final long time = WorldHelper.getTimeOfDay(world) + 6000;
			hourRotation = time * 360.0 / 12000.0;
			minuteRotation = time * 360.0 / 1000.0;
		} else {
			hourRotation = 0.0;
			minuteRotation = 0.0;
		}
		final double[] box = initBox();
		s1mtr$clockHand(box, ax, ay, az, cyaw, syaw, hourRotation, 0.15);
		s1mtr$clockHand(box, ax, ay, az, cyaw, syaw, minuteRotation, 0.24);
		return finishBox(box, EPS);
	}

	/**
	 * 一根指针：局部薄片 x[-0.01,0.01] y[-0.03,length] z=±0.1，绕 Z 旋转 -(rotation) 后
	 * 再绕 Y(0/90°)，正反各画一次（背面为 rotateY(180)）。
	 */
	private static void s1mtr$clockHand(double[] box, double ax, double ay, double az, double cyaw, double syaw,
										double rotationDeg, double length) {
		final double phi = Math.toRadians(-rotationDeg);
		final double c = Math.cos(phi);
		final double s = Math.sin(phi);
		for (int i = 0; i < 8; i++) {
			final double x = (i & 1) == 0 ? -0.01 : 0.01;
			final double y = (i & 2) == 0 ? -0.03 : length;
			final double frontZ = (i & 4) == 0 ? 0.095 : 0.105;
			// Rz(-rotation)
			final double rx = x * c - y * s;
			final double ry = x * s + y * c;
			// 正面
			expandYaw(box, ax, ay, az, cyaw, syaw, rx, ry, frontZ);
			// 背面：Ry(180°) -> (-x, y, -z)，再做底座 Ry（若 rotated=90° 则底座会把 x/z 互换）
			expandYaw(box, ax, ay, az, cyaw, syaw, -rx, ry, -frontZ);
		}
	}

	/* ================= 发车钥匙机 ================= */

	private static double[] s1mtr$keyDispenserBox(BlockEntityExtension blockEntity) {
		final BlockPos pos = blockEntity.getPos();
		// 公告板始终朝向玩家：转向与旋转都围绕方块中心 (x+0.5, y+0.5, z+0.5)。
		// 单色/无车库分支：半边长 0.5 × ROTATION_SCALE(≈0.6187) 的方片再绕 Z 转 45°，
		// 轴对齐半径 = 0.5*0.6187*√2 ≈ 0.4375 格；取 ±0.44 覆盖任意视角朝向。
		final double cx = pos.getX() + 0.5;
		final double cy = pos.getY() + 0.5;
		final double cz = pos.getZ() + 0.5;
		final double half = 0.44;
		return new double[]{cx - half, cy - half, cz - half, cx + half, cy + half, cz + half};
	}

	/* ================= 屏蔽门高转角（RenderPSDTop 玻璃尾端） ================= */

	/**
	 * 只处理玻璃尾端的高转角：下方为 {@code BlockPSDGlassEnd} 且该侧悬空（{@code air_left/air_right}
	 * 为真且非 persistent）。返回一个完整剔除箱，覆盖幕墙尾端 2 格 + 顶盖 1 格（y-2..y+1），
	 * 水平外扩 {@code 1/(√2·16)+EPS} 以包含 MTR 在顶盖格内画的弧形端盖。
	 * <p>
	 * 其余 PSD 顶盖（普通屏蔽门列/门顶/APG 玻璃等）一律返回 {@code null}，不参与本模组剔除。
	 */
	private static double[][] s1mtr$psdTopBoxes(BlockEntityExtension blockEntity) {
		if (!(blockEntity instanceof BlockPSDTop.BlockEntity)) {
			return null;
		}
		final BlockState state = blockEntity.getCachedState2();
		if (state == null) {
			return null;
		}
		final BlockPos pos = blockEntity.getPos();
		final boolean airLeft = IBlock.getStatePropertySafe(state, BlockPSDTop.AIR_LEFT);
		final boolean airRight = IBlock.getStatePropertySafe(state, BlockPSDTop.AIR_RIGHT);
		final boolean persistent = IBlock.getStatePropertySafe(state, BlockPSDTop.PERSISTENT) != BlockPSDTop.EnumPersistent.NONE;
		if (persistent || (!airLeft && !airRight)) {
			return null;
		}
		final double margin = 1.0 / (Math.sqrt(2.0) * 16.0) + EPS;
		return new double[][]{{
				pos.getX() - margin, pos.getY() - 2.0, pos.getZ() - margin,
				pos.getX() + 1.0 + margin, pos.getY() + 1.0, pos.getZ() + 1.0 + margin
		}};
	}

	/* ================= 工具 ================= */

	private static double[] initBox() {
		return new double[]{
				Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
				Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY
		};
	}

	private static void include(double[] box, double x, double y, double z) {
		if (x < box[0]) {
			box[0] = x;
		}
		if (y < box[1]) {
			box[1] = y;
		}
		if (z < box[2]) {
			box[2] = z;
		}
		if (x > box[3]) {
			box[3] = x;
		}
		if (y > box[4]) {
			box[4] = y;
		}
		if (z > box[5]) {
			box[5] = z;
		}
	}

	private static void expandYaw(double[] box, double ax, double ay, double az, double cos, double sin,
								  double px, double py, double pz) {
		include(box, ax + px * cos + pz * sin, ay + py, az - px * sin + pz * cos);
	}

	private static double[] finishBox(double[] box, double pad) {
		if (!(box[0] <= box[3])) {
			return null;
		}
		box[0] -= pad;
		box[1] -= pad;
		box[2] -= pad;
		box[3] += pad;
		box[4] += pad;
		box[5] += pad;
		return box;
	}
}
