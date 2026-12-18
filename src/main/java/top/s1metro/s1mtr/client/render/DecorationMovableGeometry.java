package top.s1metro.s1mtr.client.render;

import net.minecraft.util.math.BlockPos;
import org.mtr.core.data.Lift;
import org.mtr.mapping.holder.BlockState;
import org.mtr.mapping.holder.Direction;
import org.mtr.mapping.holder.World;
import org.mtr.mapping.mapper.BlockEntityExtension;
import org.mtr.mapping.mapper.DirectionHelper;
import org.mtr.mapping.mapper.WorldHelper;
import org.mtr.mod.Init;
import org.mtr.mod.block.BlockClock;
import org.mtr.mod.block.BlockLiftButtons;
import org.mtr.mod.block.BlockLiftPanelBase;
import org.mtr.mod.block.BlockLiftPanelEven2;
import org.mtr.mod.block.BlockLiftPanelOdd1;
import org.mtr.mod.block.BlockLiftPanelOdd2;
import org.mtr.mod.block.BlockLiftTrackFloor;
import org.mtr.mod.block.BlockPSDAPGDoorBase;
import org.mtr.mod.block.BlockPSDTop;
import org.mtr.mod.block.BlockSignalBase;
import org.mtr.mod.block.BlockSignalSemaphoreBase;
import org.mtr.mod.block.IBlock;
import org.mtr.mod.block.TripleHorizontalBlock;
import org.mtr.mod.client.MinecraftClientData;
import top.s1metro.s1mtr.mixin.client.PSDAPGDoorRenderAccessor;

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
	/** RenderPSDAPGDoor：仅电梯门（type 3/4）返回门扇实时盒，PSD/APG 类型（0/1/2）不参与。 */
	public static final int KIND_LIFT_DOOR = 6;
	/** RenderLiftPanel：多格楼层指示面板（仅带 trackPosition 的 BE 绘制整块面板）。 */
	public static final int KIND_LIFT_PANEL = 7;
	/** RenderLiftButtons：电梯按钮（按钮 + 上方楼层显示）。 */
	public static final int KIND_LIFT_BUTTONS = 8;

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
				case KIND_LIFT_DOOR:
					return s1mtr$liftDoorBox(blockEntity, renderer);
				case KIND_LIFT_PANEL:
					return s1mtr$liftPanelBox(blockEntity);
				case KIND_LIFT_BUTTONS:
					return s1mtr$liftButtonsBox(blockEntity);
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

	/* ================= 电梯门（RenderPSDAPGDoor type 3/4） ================= */

	/**
	 * 电梯门门扇（{@code RenderPSDAPGDoor} type 3 = LIFT_DOOR_EVEN_1 / type 4 = LIFT_DOOR_ODD_1）。
	 * <p>
	 * 变换：锚点 {@code (pos+0.5, pos.y, pos+0.5)} → {@code Ry(-facing.asRotation())} → {@code Rx(180)}；
	 * 再按门开度沿局部 x 平移 {@code open * (side ? -1 : 1)}（type 4 另加 {@code side ? 0.5 : -0.5}），
	 * 绘制 {@code MODEL_LIFT_LEFT/RIGHT}（x 分别 [-0.5,0.25] / [-0.25,0.5]，y[0,1]，z[0.375,0.5]），
	 * 上半格未解锁时另画锁定小盒（x 再偏移 ±0.125，y[0.25,0.625]）。
	 * type 4 的中间格（CENTER）不绘制任何内容，返回 {@link #EMPTY}。
	 */
	private static double[] s1mtr$liftDoorBox(BlockEntityExtension blockEntity, Object renderer) {
		if (!(blockEntity instanceof BlockPSDAPGDoorBase.BlockEntityBase door)) {
			return null;
		}
		if (!(renderer instanceof PSDAPGDoorRenderAccessor accessor)) {
			return null;
		}
		final int type = accessor.s1mtr$getDoorType();
		if (type != 3 && type != 4) {
			// PSD / APG 门（0/1/2）不参与本模组剔除
			return null;
		}
		final BlockState state = blockEntity.getCachedState2();
		if (state == null) {
			return null;
		}
		if (type == 4 && IBlock.getStatePropertySafe(state, TripleHorizontalBlock.CENTER)) {
			return EMPTY;
		}
		final BlockPos pos = blockEntity.getPos();
		final Direction facing = IBlock.getStatePropertySafe(state, BlockPSDAPGDoorBase.FACING);
		final boolean side = IBlock.getStatePropertySafe(state, BlockPSDAPGDoorBase.SIDE) == IBlock.EnumSide.RIGHT;
		final boolean half = IBlock.getStatePropertySafe(state, BlockPSDAPGDoorBase.HALF) == IBlock.DoubleBlockHalf.UPPER;
		final boolean unlocked = IBlock.getStatePropertySafe(state, BlockPSDAPGDoorBase.UNLOCKED);
		final double open = Math.min(door.getDoorValue(), 0.75);
		double shift = open * (side ? -1.0 : 1.0);
		if (type == 4) {
			shift += side ? 0.5 : -0.5;
		}
		double xMin = shift + (side ? -0.25 : -0.5);
		double xMax = shift + (side ? 0.5 : 0.25);
		if (half && !unlocked) {
			final double lockShift = side ? 0.125 : -0.125;
			xMin = Math.min(xMin, shift + lockShift - 0.1875);
			xMax = Math.max(xMax, shift + lockShift + 0.1875);
		}
		final double theta = Math.toRadians(-(facing == null ? 0.0F : facing.asRotation()));
		final double cos = Math.cos(theta);
		final double sin = Math.sin(theta);
		final double ax = pos.getX() + 0.5;
		final double ay = pos.getY();
		final double az = pos.getZ() + 0.5;
		final double[] box = initBox();
		for (int c = 0; c < 8; c++) {
			final double lx = (c & 1) == 0 ? xMin : xMax;
			final double ly = (c & 2) == 0 ? 0.0 : 1.0;
			final double lz = (c & 4) == 0 ? 0.375 : 0.5;
			include(box, ax + lx * cos + lz * sin, ay + ly, az - lx * sin + lz * cos);
		}
		return finishBox(box, EPS);
	}

	/* ================= 电梯楼层指示面板（RenderLiftPanel） ================= */

	/**
	 * 多格楼层指示面板：只有带 {@code trackPosition} 且被某部电梯引用的 BE 才由
	 * {@code RenderLiftPanel} 绘制整块面板（2 格 even / 3 格 odd），其余 BE 什么都不画。
	 * <p>
	 * 变换：锚点 {@code (pos+0.5, pos.y, pos+0.5)} → {@code Ry(-facing.asRotation())} →
	 * {@code T(isOdd ? -1 : -0.5, 0, 0)} → {@code Rz(180)} → {@code T(0, 0, dz)}，
	 * 其中 {@code dz = (isFlat ? 0.4375 : 0.25) - 2*SMALL_OFFSET}（SMALL_OFFSET = 0.05/16）。
	 * 绘制内容（楼层号文字/箭头/滚动显示）局部 x∈[-0.75, 0.75]、y∈[-0.56375, -0.125]（Rz 后 y 取正），
	 * 合并 tx 后覆盖整块面板并沿 facing 方向偏移 dz。
	 */
	private static double[] s1mtr$liftPanelBox(BlockEntityExtension blockEntity) {
		if (!(blockEntity instanceof BlockLiftPanelBase.BlockEntityBase panel)) {
			return null;
		}
		final World world = blockEntity.getWorld2();
		if (world == null) {
			return EMPTY;
		}
		final org.mtr.mapping.holder.BlockPos trackPosition = panel.getTrackPosition();
		if (trackPosition == null || !(world.getBlockState(trackPosition).getBlock().data instanceof BlockLiftTrackFloor)) {
			return EMPTY;
		}
		boolean hasLift = false;
		final org.mtr.core.data.Position floorPosition = Init.blockPosToPosition(trackPosition);
		for (Lift checkLift : MinecraftClientData.getInstance().lifts) {
			if (checkLift.getFloorIndex(floorPosition) >= 0) {
				hasLift = true;
				break;
			}
		}
		if (!hasLift) {
			return EMPTY;
		}
		final BlockState state = blockEntity.getCachedState2();
		if (state == null) {
			return null;
		}
		final Object blockData = state.getBlock().data;
		final boolean isOdd = blockData instanceof BlockLiftPanelOdd1 || blockData instanceof BlockLiftPanelOdd2;
		final boolean isFlat = blockData instanceof BlockLiftPanelEven2 || blockData instanceof BlockLiftPanelOdd2;
		final Direction facing = IBlock.getStatePropertySafe(state, DirectionHelper.FACING);
		final BlockPos pos = blockEntity.getPos();
		final double tx = isOdd ? -1.0 : -0.5;
		final double dz = (isFlat ? 0.4375 : 0.25) - 0.05 / 16.0 * 2.0;
		// Rz(180) 后：x' = tx - lx（lx∈[-0.75,0.75]），y' = -ly（ly∈[-0.56375,-0.125]）
		return s1mtr$facingLocalBox(pos, facing,
				tx - 0.75, tx + 0.75,
				0.125, 0.56375,
				dz - 0.03, dz + 0.03);
	}

	/* ================= 电梯按钮（RenderLiftButtons） ================= */

	/**
	 * 电梯按钮方块：BE 绘制下/上按钮平面与上方楼层显示（最多 2 部电梯）。
	 * 没有任何电梯引用其 trackPositions 时什么都不画（返回 {@link #EMPTY}）。
	 * <p>
	 * 变换：锚点 {@code (pos+0.5, pos.y, pos+0.5)} → {@code Ry(-facing.asRotation())} →
	 * {@code T(0, 0, 0.4375 - SMALL_OFFSET)}；按钮平面局部 x∈[-0.09375,0.09375]、
	 * y∈[0.03125,0.46875]；楼层显示经 {@code Rz(180)+T(-w/2,0,0)} 后局部 x∈[-w/2,w/2]
	 * （w = 1 部 0.25 / 2 部 0.375）、y∈[0.53125,0.9375]，深度再减 SMALL_OFFSET。
	 */
	private static double[] s1mtr$liftButtonsBox(BlockEntityExtension blockEntity) {
		if (!(blockEntity instanceof BlockLiftButtons.BlockEntity buttons)) {
			return null;
		}
		final World world = blockEntity.getWorld2();
		if (world == null) {
			return EMPTY;
		}
		final BlockState state = blockEntity.getCachedState2();
		if (state == null) {
			return null;
		}
		final boolean[] buttonStates = {false, false, false, false};
		final int[] matched = {0};
		buttons.forEachTrackPosition(trackPosition ->
				BlockLiftButtons.hasButtonsClient(trackPosition, buttonStates, (floorIndex, lift) -> matched[0]++));
		if (matched[0] <= 0) {
			return EMPTY;
		}
		final int count = Math.min(2, matched[0]);
		final double width = count == 1 ? 0.25 : 0.375;
		final boolean hasButtons = buttonStates[0] || buttonStates[1];
		final double yMin = hasButtons ? 0.03125 : 0.53125;
		final double zMin = 0.4375 - 0.05 / 16.0 - 0.03;
		final double zMax = 0.4375 - 0.05 / 16.0 + 0.03;
		final Direction facing = IBlock.getStatePropertySafe(state, DirectionHelper.FACING);
		final BlockPos pos = blockEntity.getPos();
		return s1mtr$facingLocalBox(pos, facing,
				-width * 0.5, width * 0.5,
				yMin, 0.9375,
				zMin, zMax);
	}

	/**
	 * 局部盒（锚点 = (pos.x+0.5, pos.y, pos.z+0.5)，先 Ry(-facing.asRotation())）转世界 AABB。
	 * facing 为水平朝向，旋转为 90° 整数倍，8 角变换后取世界包围盒并加 {@link #EPS} 裕量。
	 */
	private static double[] s1mtr$facingLocalBox(BlockPos pos, Direction facing,
												 double xMin, double xMax,
												 double yMin, double yMax,
												 double zMin, double zMax) {
		final double theta = Math.toRadians(-(facing == null ? 0.0F : facing.asRotation()));
		final double cos = Math.cos(theta);
		final double sin = Math.sin(theta);
		final double ax = pos.getX() + 0.5;
		final double ay = pos.getY();
		final double az = pos.getZ() + 0.5;
		final double[] box = initBox();
		for (int c = 0; c < 8; c++) {
			final double lx = (c & 1) == 0 ? xMin : xMax;
			final double ly = (c & 2) == 0 ? yMin : yMax;
			final double lz = (c & 4) == 0 ? zMin : zMax;
			include(box, ax + lx * cos + lz * sin, ay + ly, az - lx * sin + lz * cos);
		}
		return finishBox(box, EPS);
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
