package top.s1metro.s1mtr.client.render;

import net.minecraft.util.math.BlockPos;
import org.mtr.mapping.holder.BlockState;
import org.mtr.mapping.holder.Direction;
import org.mtr.mapping.holder.World;
import org.mtr.mapping.mapper.BlockEntityExtension;
import org.mtr.mapping.mapper.DirectionHelper;
import org.mtr.mapping.mapper.WorldHelper;
import org.mtr.mod.block.BlockAPGGlass;
import org.mtr.mod.block.BlockAPGGlassEnd;
import org.mtr.mod.block.BlockClock;
import org.mtr.mod.block.BlockPSDAPGDoorBase;
import org.mtr.mod.block.BlockPSDTop;
import org.mtr.mod.block.BlockSignalBase;
import org.mtr.mod.block.BlockSignalSemaphoreBase;
import org.mtr.mod.block.IBlock;
import org.mtr.mod.block.TripleHorizontalBlock;
import top.s1metro.s1mtr.mixin.client.PSDAPGDoorRenderAccessor;

/**
 * 装饰方块里由 MTR 方块实体渲染器绘制的「可动部件」与「局部渲染部件」的实时世界判定盒。
 * <p>
 * 装饰方块本体（静态方块模型）由原版区块剔除负责，不参与本模组剔除；真正需要本模组按 BE 渲染内容
 * 判定的是方块实体渲染器画出来的那部分几何：
 * <ul>
 *   <li>{@code RenderPSDAPGDoor}：屏蔽门/安全门/电梯门门扇（随 {@code doorValue} 沿滑轨平移，
 *       含端部拼接扇、锁定标识、APG 门灯）；</li>
 *   <li>{@code RenderSignalSemaphore}：臂板信号机转臂（随 {@code angle1/angle2} 绕轴旋转，双面各一）；</li>
 *   <li>{@code RenderClock}：时钟时针/分针（绕盘面旋转，正反两面）；</li>
 *   <li>{@code RenderDriverKeyDispenser}：发车钥匙机旋转钥匙/箭头（朝向玩家的公告板）；</li>
 *   <li>{@code RenderPSDTop}：屏蔽门顶盖 BE 只绘制顶盖上的路线图/色带和尾端弧形端盖（都在顶盖这一格内，
 *       不向下延伸）；</li>
 *   <li>{@code RenderAPGGlass}：APG 玻璃 BE 只在上半格画站名/色带/路线图，下半格不绘制任何东西。</li>
 * </ul>
 * 盒坐标按 MTR 对应渲染器里的 {@code StoredMatrixTransformations} 与模型局部坐标逐角变换求得，
 * 与真实渲染位置同口径；每帧按当前动画状态重算（无缓存，避免门扇/臂板运动后框滞后）。
 */
public final class DecorationMovableGeometry {

	/** 渲染器类型：非特殊几何 / 门 / 臂板信号机 / 时钟 / 钥匙机 / PSD 顶盖 / APG 玻璃。 */
	public static final int KIND_NONE = 0;
	public static final int KIND_DOOR = 1;
	public static final int KIND_SEMAPHORE = 2;
	public static final int KIND_CLOCK = 3;
	public static final int KIND_KEY_DISPENSER = 4;
	public static final int KIND_PSD_TOP = 5;
	public static final int KIND_APG_GLASS = 6;

	/** 渲染器本身不绘制任何内容（如三格电梯门中间格），调用方应直接跳过。 */
	public static final double[] EMPTY = new double[0];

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
				case KIND_DOOR:
					return s1mtr$doorBox(blockEntity, renderer);
				case KIND_SEMAPHORE:
					return s1mtr$semaphoreBox(blockEntity);
				case KIND_CLOCK:
					return s1mtr$clockBox(blockEntity);
				case KIND_KEY_DISPENSER:
					return s1mtr$keyDispenserBox(blockEntity);
				case KIND_PSD_TOP:
					return s1mtr$psdTopBox(blockEntity);
				case KIND_APG_GLASS:
					return s1mtr$apgGlassBox(blockEntity);
				default:
					return null;
			}
		} catch (Throwable ignored) {
			return null;
		}
	}

	/* ================= 屏蔽门 / 安全门 / 电梯门 ================= */

	private static double[] s1mtr$doorBox(BlockEntityExtension blockEntity, Object renderer) {
		if (!(blockEntity instanceof BlockPSDAPGDoorBase.BlockEntityBase door)) {
			return null;
		}
		final BlockState state = blockEntity.getCachedState2();
		if (state == null || !(renderer instanceof PSDAPGDoorRenderAccessor rendererAccessor)) {
			return null;
		}
		final int type = rendererAccessor.s1mtr$getDoorType();
		final BlockPos pos = blockEntity.getPos();
		final Direction facing = IBlock.getStatePropertySafe(state, DirectionHelper.FACING);
		final double yaw = Math.toRadians(-(facing == null ? 0.0F : facing.asRotation()));
		final double cos = Math.cos(yaw);
		final double sin = Math.sin(yaw);
		final double ax = pos.getX() + 0.5;
		final double ay = pos.getY();
		final double az = pos.getZ() + 0.5;
		final boolean side = IBlock.getStatePropertySafe(state, IBlock.SIDE) == IBlock.EnumSide.RIGHT;
		final boolean half = IBlock.getStatePropertySafe(state, IBlock.HALF) == IBlock.DoubleBlockHalf.UPPER;
		final boolean end = IBlock.getStatePropertySafe(state, BlockPSDAPGDoorBase.END);
		final boolean unlocked = IBlock.getStatePropertySafe(state, BlockPSDAPGDoorBase.UNLOCKED);
		final double sideSign = side ? -1.0 : 1.0;
		final double doorValue = door.getDoorValue();
		final double open = Math.min(Math.max(doorValue, 0.0), type >= 3 ? 0.75 : 1.0);
		final double leafShift = open * sideSign;
		final double[] box = initBox();

		switch (type) {
			case 0:
			case 1:
				if (half) {
					// 门顶指示灯（1×1 像素小方块，锚点在方块顶面 +1.0..+1.0625，不跟随门扇平移）：
					// 局部 x 贴左右边、z 像素 [-3,-2] 经 Rx180 后落在 z 正侧。
					if (side) {
						s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, 0.4375, -1.0625, -0.1875, 0.5, -1.0, -0.125, 0.0, 1.0, 0.0);
					} else {
						s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.5, -1.0625, -0.1875, -0.4375, -1.0, -0.125, 0.0, 1.0, 0.0);
					}
				}
				if (end) {
					if (side) {
						// 端部主扇 RIGHT_1（x 0..0.5）跟随门扇平移；拼接扇 RIGHT_2（x -0.5..0）平移 open/2
						s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, 0.0, -1.0, -0.5, 0.5, 0.0, -0.375, leafShift, 1.0, 0.0);
						s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.5, -1.0, -0.375, 0.0, 0.0, -0.25, leafShift * 0.5, 1.0, 0.0);
					} else {
						s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.5, -1.0, -0.5, 0.0, 0.0, -0.375, leafShift, 1.0, 0.0);
						s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, 0.0, -1.0, -0.375, 0.5, 0.0, -0.25, leafShift * 0.5, 1.0, 0.0);
					}
				} else {
					s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.5, -1.0, -0.5, 0.5, 0.0, -0.375, leafShift, 1.0, 0.0);
				}
				if (half && !unlocked) {
					s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.1875, -0.625, -0.45, 0.1875, -0.25, -0.425,
							leafShift + (end ? (side ? 0.25 : -0.25) : 0.0), 1.0, 0.0);
				}
				break;
			case 2:
				if (half) {
					// APG 门上半扇（高 8px）+ 锁定标识
					s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.5, -0.5, -0.4375, 0.5, 0.0, -0.375, leafShift, 1.0, 0.0);
					if (!unlocked) {
						s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.1875, -0.375, -0.45, 0.1875, 0.0, -0.425, leafShift, 1.0, 0.0);
					}
					// 门灯：仅上方门且邻格是 APG 玻璃/端玻璃时渲染，不跟随门扇平移
					final World world = blockEntity.getWorld2();
					if (world != null && facing != null) {
						final Direction neighborDir = side ? facing.rotateYClockwise() : facing.rotateYCounterclockwise();
						final Object neighborBlock = world.getBlockState(blockEntity.getPos2().offset(neighborDir)).getBlock().data;
						if (neighborBlock instanceof BlockAPGGlass || neighborBlock instanceof BlockAPGGlassEnd) {
							// ModelAPGDoorLight：骨块 x±0.03125、y[-0.5625,-0.5]、z[-0.4375,-0.25]，
							// 子块绕 X 转 22.5° 后 y 到 -0.432、z 到 -0.484；scale(0.5,1,1) 已并入。
							s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.03125, -0.57, -0.49, 0.03125, -0.43, -0.25,
									0.0, 0.5, side ? -0.515625 : 0.515625);
						}
					}
				} else {
					// APG 门下半扇：主体 16px + 底部斜角小扇合并范围
					s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.5, -1.0, -0.5, 0.5, 0.0, -0.367, leafShift, 1.0, 0.0);
				}
				break;
			case 3:
			case 4:
				if (type == 4 && IBlock.getStatePropertySafe(state, TripleHorizontalBlock.CENTER)) {
					// 三格电梯门的中间格渲染器直接 break，不绘制任何东西
					return EMPTY;
				}
				final double extraShift = type == 4 ? (side ? 0.5 : -0.5) : 0.0;
				final double liftShift = leafShift + extraShift;
				if (side) {
					s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.25, -1.0, -0.5, 0.5, 0.0, -0.375, liftShift, 1.0, 0.0);
				} else {
					s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.5, -1.0, -0.5, 0.25, 0.0, -0.375, liftShift, 1.0, 0.0);
				}
				if (half && !unlocked) {
					s1mtr$doorLocalBox(box, ax, ay, az, cos, sin, -0.1875, -0.625, -0.45, 0.1875, -0.25, -0.425,
							liftShift + (side ? 0.125 : -0.125), 1.0, 0.0);
				}
				break;
			default:
				return null;
		}
		return finishBox(box, EPS);
	}

	/**
	 * 把门模型局部盒（MTR 模型像素坐标 /16 后的格坐标，尚未做 rotateX(180)）变换到世界并并入 AABB。
	 * 渲染矩阵：T(anchor) · Ry(-facing.asRotation()) · Rx(180°) · T(局部平移)；
	 * 额外支持 x 轴缩放（APG 门灯 scale(0.5,1,1)）与缩放后平移。
	 */
	private static void s1mtr$doorLocalBox(double[] box, double ax, double ay, double az, double cos, double sin,
										  double x0, double y0, double z0, double x1, double y1, double z1,
										  double shiftX, double scaleX, double scaleShiftX) {
		final double sx0 = x0 * scaleX + scaleShiftX;
		final double sx1 = x1 * scaleX + scaleShiftX;
		for (int i = 0; i < 8; i++) {
			final double mx = ((i & 1) == 0 ? sx0 : sx1) + shiftX;
			final double my = (i & 2) == 0 ? y0 : y1;
			final double mz = (i & 4) == 0 ? z0 : z1;
			// Rx(180°)：(x, y, z) -> (x, -y, -z)
			final double px = mx;
			final double py = -my;
			final double pz = -mz;
			// Ry(-facing.asRotation())：x' = x cos + z sin，z' = -x sin + z cos
			final double wx = ax + px * cos + pz * sin;
			final double wy = ay + py;
			final double wz = az - px * sin + pz * cos;
			include(box, wx, wy, wz);
		}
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

	/* ================= 屏蔽门顶盖（RenderPSDTop） ================= */

	/**
	 * RenderRouteBase 的展示部分只占顶盖方块这一格（不向下延伸）：
	 * 路线图/箭头 y∈[1.5/16+off, 8.5/16+off]、色带 y∈[1/16+off, 1.5/16+off]，都在本地 z0=(2-0.05)/16 处；
	 * 非 persistent 且尾端 airLeft/airRight 时还会画 psd_top.png 弧形端盖（y 0..1、水平向块外偏 ~0.05）。
	 * persistent 时整体上移 PERSISTENT_OFFSET_SMALL=7.5/16。
	 */
	private static double[] s1mtr$psdTopBox(BlockEntityExtension blockEntity) {
		final BlockState state = blockEntity.getCachedState2();
		if (state == null) {
			return null;
		}
		final BlockPos pos = blockEntity.getPos();
		final Direction facing = IBlock.getStatePropertySafe(state, DirectionHelper.FACING);
		final double yaw = Math.toRadians(-(facing == null ? 0.0F : facing.asRotation()));
		final double cos = Math.cos(yaw);
		final double sin = Math.sin(yaw);
		final double ax = pos.getX() + 0.5;
		final double ay = pos.getY();
		final double az = pos.getZ() + 0.5;
		final boolean persistent = IBlock.getStatePropertySafe(state, BlockPSDTop.PERSISTENT) != BlockPSDTop.EnumPersistent.NONE;
		final boolean airLeft = IBlock.getStatePropertySafe(state, BlockPSDTop.AIR_LEFT);
		final boolean airRight = IBlock.getStatePropertySafe(state, BlockPSDTop.AIR_RIGHT);
		// RenderRouteBase 展示变换：T(0,1,0)·Rz(180)·T(-0.5, -off, z0)
		// 本地 (x,y,z) → 朝向坐标系 (0.5-x, 1+off-y, z+z0)
		final double off = persistent ? BlockPSDTop.PERSISTENT_OFFSET_SMALL : 0.0;
		final double z0 = (2.0 - 0.05) / 16.0;
		final double e = 1.0 / (Math.sqrt(2.0) * 16.0);
		final double[] box = initBox();
		// 路线图/箭头（y 1.5/16..8.5/16）与色带（y 1/16..1.5/16）
		includeLocalBox(box, ax, ay, az, cos, sin, -0.5, 0.0625 + off, z0, 0.5, 0.53125 + off, z0);
		if (!persistent && (airLeft || airRight)) {
			// 端头色带沿弧面延伸段（本地 z -0.625-E .. 0.125-E）
			includeLocalBox(box, ax, ay, az, cos, sin, -0.5 + e, 0.0625, z0 - 0.625 - e, 0.5 - e, 0.09375, z0 + 0.125 - e);
			// 弧形端盖 psd_top.png（本地 y 0..1，z -0.5-E..0.5）
			if (airLeft) {
				includeLocalBox(box, ax, ay, az, cos, sin, -0.25 - e, 0.0, -0.5 - e, 0.5, 1.0, 0.5);
			}
			if (airRight) {
				includeLocalBox(box, ax, ay, az, cos, sin, -0.5, 0.0, -0.5 - e, 0.25 + e, 1.0, 0.5);
			}
		}
		return finishBox(box, EPS);
	}

	/* ================= APG 玻璃（RenderAPGGlass） ================= */

	/**
	 * 下半格 getRenderType 返回 NONE、renderAdditional 也不绘制 → 渲染器什么都不画，直接 EMPTY 跳过；
	 * 单格（SIDE_EXTENDED=SINGLE）同样不画。上半格只画站名/色带/路线图：
	 * 变换 T(0,1,0)·Rz(180)·T(-0.5, 0, z0)，z0=4/16；
	 * 展示面 y∈[3.5/16, 8/16]（本地 y 8/16..12/16 翻转），z 位于 z0 与 z0+0.125。
	 */
	private static double[] s1mtr$apgGlassBox(BlockEntityExtension blockEntity) {
		final BlockState state = blockEntity.getCachedState2();
		if (state == null) {
			return null;
		}
		if (IBlock.getStatePropertySafe(state, IBlock.HALF) != IBlock.DoubleBlockHalf.UPPER) {
			return EMPTY;
		}
		if (IBlock.getStatePropertySafe(state, IBlock.SIDE_EXTENDED) == IBlock.EnumSide.SINGLE) {
			return EMPTY;
		}
		final BlockPos pos = blockEntity.getPos();
		final Direction facing = IBlock.getStatePropertySafe(state, DirectionHelper.FACING);
		final double yaw = Math.toRadians(-(facing == null ? 0.0F : facing.asRotation()));
		final double cos = Math.cos(yaw);
		final double sin = Math.sin(yaw);
		final double ax = pos.getX() + 0.5;
		final double ay = pos.getY();
		final double az = pos.getZ() + 0.5;
		final double z0 = 4.0 / 16.0;
		final double[] box = initBox();
		// 路线图/箭头 + 站名（y 4/16..8/16）与色带（y 3.5/16..4/16）；z ∈ [z0, z0+0.125]
		includeLocalBox(box, ax, ay, az, cos, sin, -0.5, 0.21875, z0, 0.5, 0.5, z0 + 0.125);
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

	/** 把朝向坐标系下的轴对齐局部盒（已含锚点偏移，不再做 Rx(180)）8 角变换并入世界 AABB。 */
	private static void includeLocalBox(double[] box, double ax, double ay, double az, double cos, double sin,
										double x0, double y0, double z0, double x1, double y1, double z1) {
		for (int i = 0; i < 8; i++) {
			expandYaw(box, ax, ay, az, cos, sin,
					(i & 1) == 0 ? x0 : x1,
					(i & 2) == 0 ? y0 : y1,
					(i & 4) == 0 ? z0 : z1);
		}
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
