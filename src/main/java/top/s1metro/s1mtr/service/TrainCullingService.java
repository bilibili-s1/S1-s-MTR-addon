package top.s1metro.s1mtr.service;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.Perspective;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.Frustum;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.Util;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.mtr.core.data.VehicleCar;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.ints.IntObjectImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mapping.holder.Vector3d;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.client.VehicleRidingMovement;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.StoredMatrixTransformations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 基于 MTR 内部位置计算算法的列车遮挡服务。
 * <p>
 * 射线起点为计算原点：车厢中心世界坐标向上偏移 2 个方块。
 * 按精度档位（1-4）生成检查点，对每个检查点做视锥体检查 + 朝摄像机的射线遮挡采样，
 * 任一检查点可见则该车厢可见，否则剔除。
 * <p>
 * 档位定义：
 * <ul>
 *   <li>1档：渲染锚点向上2格（计算原点）朝摄像机发射一根射线</li>
 *   <li>2档：在计算原点高度平面上，额外检查头部和尾部 bogie 的水平位置</li>
 *   <li>3档：头尾端面各4个角点（横向±1.25格，高度 cy+1.5 / cy-1.0），共8个角点；端面中轴点沿用2档</li>
 *   <li>长度基准：检查点总长按车长减 0.5 格，两端各向内 0.25 格</li>
 *   <li>4档：在3档基础上，沿车长的纵向中轴截面放4个点（车长 ±halfLen/3、高度 ±0.5，取中间1/3段，呈2×2），防止墙中间挖洞时整节不渲染</li>
 * </ul>
 */
public final class TrainCullingService {

	private static final double CULL_DIST_SQ = 25000000.0;
	/** 单条射线最大采样步数；步长会按射线长度自动放大，避免远距离射线吃掉整帧。 */
	private static final int MAX_RAY_STEPS = 96;
	/** 默认视锥半角（对应 Minecraft 默认 FOV 70°），仅在读取客户端 FOV 失败时使用。 */
	private static final double DEFAULT_HALF_FOV_DEG = 35.0;
	/** 视锥判定的固定安全裕量（度），覆盖动态 FOV（速度/寒风效果）与视角抖动。 */
	private static final double FRUSTUM_MARGIN_DEG = 6.0;
	/** 视锥半角上限，避免贴近车厢时角半径裕量把阈值推过 90°。 */
	private static final double MAX_HALF_FOV_DEG = 89.0;
	private static final double DEFAULT_HEIGHT = 3.0;
	/** 车厢宽度兜底值（MTR 未提供宽度时使用）。 */
	private static final double DEFAULT_WIDTH = 2.8;
	/** 3档角点横向偏移：从中轴往车厢两侧各扩 1.25 格（原 1.5，向中轴靠拢 0.25）。 */
	private static final double CORNER_LATERAL = 1.25;
	/** 3档角点上层高度：渲染锚点 +1.5 格（原 +2.5，下移 1 格）。 */
	private static final double CORNER_UPPER_Y = 1.5;
	/** 3档角点下层高度：渲染锚点 -1.0 格（原 -0.5，向下 0.5）。 */
	private static final double CORNER_LOWER_Y = -1.0;
	/** 检查点计算时车厢长度的缩短量：总长减 0.5 格（两端各内收 0.25）。 */
	private static final double CAR_LENGTH_INSET = 0.5;
	/** 轨道段角点距中轴的横向距离：轨道两端各向两侧扩 1.25 格。 */
	private static final double RAIL_CORNER_LATERAL = 1.25;

	/**
	 * 静态遮挡剔除滞回：连续遮挡达到此时长才隐藏（毫秒）。
	 * 远距离射线在遮挡方块边缘擦过时，视角微小变化即可使命中状态逐帧翻转，
	 * 短于此时长的抖动全部滤除，表现为铁轨/装饰稳定可见或稳定隐藏。
	 */
	private static final long OCCLUSION_HIDE_MS = 400;

	/** 静态遮挡剔除滞回：已隐藏的物件连续可见达到此时长才恢复渲染（毫秒）。 */
	private static final long OCCLUSION_SHOW_MS = 200;

	/** 全遮挡后延迟剔除的帧数，避免检查点在孔洞间快速移动导致列车闪现（仅列车路径使用）。 */
	private static final int OCCLUSION_DELAY_TICKS = 5;

	/** 调试射线采样步长（方块）。 */
	private static final double RAY_STEP = 0.5;

	/** 当前帧正在被渲染的列车，供 /getcarpos 查询。 */
	private final Map<Long, VehicleExtension> renderedVehicles = new HashMap<>();

	/** 车厢遮挡状态（key = vehicleId*65536+carNumber，value = [连续全遮挡帧数, 最后更新帧号]）。 */
	private final Map<Long, int[]> occlusionFrames = new HashMap<>();

	/** 本帧剔除判定缓存（key = carKey，value = [是否剔除(1/0), 帧号]）；MTR 双渲染路径共享，避免重复累计帧数。 */
	private final Map<Long, int[]> cullDecisions = new HashMap<>();

	/**
	 * part / bogie 级遮挡帧数（key = 复合 key，value = [连续全遮挡帧数, 最后更新帧号]）。
	 * 4 档时每个部件、转向架独立累计 5 tick，与车厢级计数互不干扰。
	 */
	private final Map<Long, int[]> subPartOcclusion = new HashMap<>();

	/** 本帧 part 序号，由 DynamicVehicleModelCullMixin 每渲染一个部件递增，作为 part 复合 key 低位。 */
	private int framePartIndex = 0;

	/** 每节车厢最近一次渲染时的锚点（渲染锚点向上2格），key = vehicleId*65536+carNumber，value = [x,y,z,最后更新帧号]。 */
	private final Map<Long, double[]> carAnchors = new HashMap<>();

	/** 帧计数，用于清理已经消失车厢的遮挡状态。 */
	private int frameId = 0;

	/* ===== F3 渲染统计 ===== */

	/** 本帧进入列车组件渲染入口的次数（每个 ModelPropertiesPart.render 调用算一个组件）。 */
	private int frameComponentsTotal = 0;

	/** 本帧实际渲染（未被剔除）的列车组件数。 */
	private int frameComponentsRendered = 0;

	/** 本帧 MTR 渲染的三角面数（VertexArray.draw 累加，索引数/3）。 */
	private int frameTriangles = 0;

	/** 本帧判定为剔除的车厢数。 */
	private int frameCarsCulled = 0;

	/** 本帧判定为剔除的 part / bogie 数（4 档）。 */
	private int frameSubPartsCulled = 0;

	/* ===== 冻结射线（/s1ray freeze / clean） ===== */

	/** 冻结射线列表；每条持有车厢几何快照，检查点按当前配置动态生成。 */
	private final List<FrozenRay> frozenRays = new ArrayList<>();

	/** 方块 -> 订阅它的冻结射线，方块变化时重算这些射线。 */
	private final Map<BlockPos, List<FrozenRay>> blockSubscriptions = new HashMap<>();

	/** freeze 那一刻的相机视点（世界坐标），作为所有射线的终点。 */
	private Vec3d frozenCamPos;

	/** 生成冻结射线检查点所用的精度；配置变化时自动重建。 */
	private int frozenPrecision = -1;

	private boolean freezeActive = false;

	private TrainCullingService() {
	}

	public static TrainCullingService get() {
		return Holder.INSTANCE;
	}

	/** 供 DynamicVehicleModelCullMixin 调用，注册本帧正在渲染的列车。 */
	public void s1mtr$registerRenderedVehicle(VehicleExtension vehicle) {
		renderedVehicles.put(vehicle.getId(), vehicle);
	}

	/** 获取当前渲染中的列车映射（vehicleId -> VehicleExtension）。 */
	public Map<Long, VehicleExtension> s1mtr$getRenderedVehicles() {
		return renderedVehicles;
	}

	/** 渲染时记录车厢真实锚点（渲染锚点向上2格），供 freeze 使用。 */
	public void s1mtr$cacheCarAnchor(long vehicleId, int carNumber, double x, double y, double z) {
		carAnchors.put(vehicleId * 65536L + carNumber, new double[]{x, y, z, frameId});
	}

	/** 读取车厢缓存锚点；未渲染过则返回 null。 */
	public double[] s1mtr$getCarAnchor(long vehicleId, int carNumber) {
		return carAnchors.get(vehicleId * 65536L + carNumber);
	}

	/** 每帧开始时清空渲染缓存，并清理已消失车厢的遮挡状态与锚点（超过 60 帧未更新）。 */
	public void clear() {
		renderedVehicles.clear();
		frameId++;
		occlusionFrames.values().removeIf(state -> frameId - state[1] > 2);
		cullDecisions.values().removeIf(state -> frameId - state[1] > 2);
		subPartOcclusion.values().removeIf(state -> frameId - state[1] > 2);
		staticOcclusion.values().removeIf(state -> frameId - state[2] > 2);
		railSegmentOcclusion.values().removeIf(state -> frameId - state[2] > 2);
		carAnchors.values().removeIf(anchor -> frameId - anchor[3] > 60);
		framePartIndex = 0;
		frameComponentsTotal = 0;
		frameComponentsRendered = 0;
		frameTriangles = 0;
		frameCarsCulled = 0;
		frameSubPartsCulled = 0;
	}

	/** 统计一个进入渲染的列车组件。 */
	public void s1mtr$countComponent() {
		frameComponentsTotal++;
	}

	/** 统计一个实际渲染（未被剔除）的列车组件。 */
	public void s1mtr$countRenderedComponent() {
		frameComponentsRendered++;
	}

	/** 组件被剔除，回退渲染计数。 */
	public void s1mtr$countCancelledComponent() {
		frameComponentsRendered--;
	}

	/** 累加本帧 MTR 渲染的三角面数。 */
	public void s1mtr$addTriangles(int count) {
		if (count > 0) {
			frameTriangles += count;
		}
	}

	/** 获取本帧渲染统计文本，供 F3 显示。 */
	public String s1mtr$getRenderStatsText() {
		return "S1MTR cars culled: " + frameCarsCulled
				+ " / parts: " + frameComponentsRendered + "/" + frameComponentsTotal
				+ " / triangles: " + frameTriangles;
	}

	/**
	 * 车厢可见性延迟判定：连续全遮挡达到 {@link #OCCLUSION_DELAY_TICKS} 帧后才剔除。
	 * 中途任意一帧恢复可见即清零计数，避免在孔洞之间快速闪现。
	 *
	 * @return true 表示本帧应剔除该车厢
	 */
	public boolean s1mtr$shouldCull(long carKey, boolean visible) {
		int[] state = occlusionFrames.computeIfAbsent(carKey, k -> new int[2]);
		state[1] = frameId;
		if (visible) {
			state[0] = 0;
			return false;
		}
		state[0]++;
		return state[0] >= OCCLUSION_DELAY_TICKS;
	}

	/** 静态物件（轨道/装饰）遮挡滞回状态（key = 方块坐标打包，value = [当前判定 0可见/1剔除, 候选起始毫秒, 最后更新帧号]）。 */
	private final Map<Long, long[]> staticOcclusion = new HashMap<>();

	/** 轨道分段独立剔除状态（key = 段中心方块坐标，value 同 {@link #staticOcclusion}）。 */
	private final Map<Long, long[]> railSegmentOcclusion = new HashMap<>();

	/** 每帧清理由 getFrameId 判断过期，静态物件使用时间滞回（见 {@link #OCCLUSION_HIDE_MS}）。 */
	public int s1mtr$getFrameId() {
		return frameId;
	}

	/**
	 * 世界点的可见性判定（视锥 + 遮挡），供装饰等物件复用。
	 */
	public boolean s1mtr$isWorldPointVisible(double x, double y, double z) {
		return s1mtr$isWorldPointVisible(x, y, z, true);
	}

	/**
	 * 世界点的可见性判定。
	 *
	 * @param includeFrustum 是否做视锥判定。轨道段传 false：MTR 自身已按视锥剔除屏幕外的段，
	 *                       这里的圆锥近似比真实视锥更严格，会让屏幕边缘仍可见的段被误剔除。
	 */
	public boolean s1mtr$isWorldPointVisible(double x, double y, double z, boolean includeFrustum) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null || client.player == null) {
			return true;
		}
		Camera camera = ((top.s1metro.s1mtr.mixin.client.GameRendererAccessor) client.gameRenderer).s1mtr$getCamera();
		if (camera == null) {
			return true;
		}
		return s1mtr$pointVisible(client, camera, camera.getPos(), x, y, z, 0.0, includeFrustum);
	}

	/**
	 * 世界包围盒可见性：整盒先做一次真实视锥判定，再取 8 个角点 + 正中央共 9 点做遮挡判定，
	 * 任一点未被遮挡即视为可见。
	 * <p>
	 * 用于装饰模型：单点判定会在"模型延伸出方块中心"时误剔除，多点能覆盖横向/高度方向的外沿。
	 */
	public boolean s1mtr$isWorldBoxVisible(double minX, double minY, double minZ,
										   double maxX, double maxY, double maxZ) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null || client.player == null) {
			return true;
		}
		Camera camera = ((top.s1metro.s1mtr.mixin.client.GameRendererAccessor) client.gameRenderer).s1mtr$getCamera();
		if (camera == null) {
			return true;
		}
		Vec3d camPos = camera.getPos();

		Frustum frustum = s1mtr$currentFrustum();
		boolean frustumChecked = frustum != null;
		if (frustumChecked && !frustum.isVisible(new Box(minX, minY, minZ, maxX, maxY, maxZ))) {
			return false;
		}

		double cx = (minX + maxX) / 2.0;
		double cy = (minY + maxY) / 2.0;
		double cz = (minZ + maxZ) / 2.0;
		double[][] points = {
				{cx, cy, cz},
				{minX, minY, minZ}, {maxX, minY, minZ}, {minX, minY, maxZ}, {maxX, minY, maxZ},
				{minX, maxY, minZ}, {maxX, maxY, minZ}, {minX, maxY, maxZ}, {maxX, maxY, maxZ}
		};
		for (double[] p : points) {
			// frustumChecked 时整盒已判过视锥，这里只补遮挡，避免 9 次重复视锥计算。
			if (s1mtr$pointVisible(client, camera, camPos, p[0], p[1], p[2], 0.0, !frustumChecked)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 静态物件遮挡剔除：带时间滞回——连续遮挡达到 {@link #OCCLUSION_HIDE_MS} 才剔除，
	 * 已剔除的连续可见达到 {@link #OCCLUSION_SHOW_MS} 才恢复。
	 * 远距离射线擦过遮挡方块边缘时命中状态会逐帧翻转，短于滞回窗口的抖动全部滤除。
	 * key 由方块坐标打包，轨道段与装饰方块各自独立累计。
	 */
	public boolean s1mtr$shouldCullStatic(long key, boolean visible) {
		return s1mtr$occlusionHysteresis(staticOcclusion, key, visible);
	}

	/**
	 * 静态遮挡滞回状态机。
	 * <p>
	 * state = [当前判定(0 可见 / 1 剔除), 候选起始毫秒(0=无候选), 最后更新帧号]。
	 * 判定翻转必须持续保持相反状态满窗口时长才生效，期间任一帧回到当前状态即重置候选。
	 */
	private boolean s1mtr$occlusionHysteresis(Map<Long, long[]> map, long key, boolean visible) {
		final long now = Util.getMeasuringTimeMs();
		final long[] state = map.computeIfAbsent(key, k -> new long[]{0, 0, frameId});
		state[2] = frameId;
		final boolean culled = state[0] != 0;
		long pending = state[1];

		boolean newDecisionVisible;
		if (visible) {
			if (!culled) {
				newDecisionVisible = true;
				pending = 0;
			} else {
				// 已剔除：连续可见满 SHOW_MS 才恢复
				if (pending == 0) {
					pending = now;
				}
				newDecisionVisible = now - pending >= OCCLUSION_SHOW_MS;
				if (newDecisionVisible) {
					pending = 0;
				}
			}
		} else {
			if (culled) {
				newDecisionVisible = false;
				pending = 0;
			} else {
				// 当前可见：连续遮挡满 HIDE_MS 才剔除
				if (pending == 0) {
					pending = now;
				}
				newDecisionVisible = now - pending < OCCLUSION_HIDE_MS;
				if (!newDecisionVisible) {
					pending = 0;
				}
			}
		}

		state[0] = newDecisionVisible ? 0 : 1;
		state[1] = pending;
		return !newDecisionVisible;
	}

	/** /s1ray freeze 最近一次冻结的车厢数量。 */
	private int lastFreezeCarCount;

	/**
	 * 轨道分段剔除：一段取 5 个采样点——模型两端的 4 个角点（每端沿中轴横向 ±{@link #RAIL_CORNER_LATERAL} 格）
	 * 加段正中央一点。前后端中轴与高度均取自轨道自身的定义参数（MTR 传给 renderRail 的几何），
	 * 任一点可见即保留该段。每段经 {@link #s1mtr$occlusionHysteresis} 做时间滞回：
	 * 远距离射线在遮挡方块边缘擦过时命中状态逐帧翻转，滞回窗口内的抖动全部滤除，
	 * 不会表现为铁轨突然消失/出现。每段按 blockPos 独立判定，
	 * 使一条长轨道能逐段消失/出现，而不是整条一起弹出。
	 * <p>
	 * 参数对应 MTR {@code RailMath.renderSegment} 传给 {@code renderRail} 的前 10 个 double：
	 * 后端两侧 (rearAx,rearAz)/(rearBx,rearBz)、前端两侧 (frontAx,frontAz)/(frontBx,frontBz)、
	 * 后端高度 rearY、前端高度 frontY。每端两点取中点得中轴点，连线方向即轨道走向，
	 * 其水平法向为横向，角点统一从中轴沿横向扩 1.25 格。
	 *
	 * @return true 表示本帧应剔除该段
	 */
	public boolean s1mtr$shouldCullRailSegment(
			long key,
			double rearAx, double rearAz, double rearBx, double rearBz,
			double frontAx, double frontAz, double frontBx, double frontBz,
			double rearY, double frontY
	) {
		double[][] points = s1mtr$railSegmentCheckPoints(
				rearAx, rearAz, rearBx, rearBz, frontAx, frontAz, frontBx, frontBz, rearY, frontY);

		// 轨道段只做遮挡判定，不做视锥判定：MTR 渲染链自身已按视锥剔除屏幕外的段，
		// 而 s1mtr$inFrustum 是水平 FOV/2 + 6° 的圆锥近似（无 carRadius 裕量），
		// 比真实视锥更严。若在此也判视锥，5 点同时落进圆锥外就会把屏幕边缘仍可见的段误剔除。
		boolean visible = false;
		for (double[] p : points) {
			if (s1mtr$isWorldPointVisible(p[0], p[1], p[2], false)) {
				visible = true;
				break;
			}
		}

		return s1mtr$occlusionHysteresis(railSegmentOcclusion, key, visible);
	}

	/**
	 * 生成轨道段的 5 个判定点（两端 4 角 + 正中央），供分段遮挡判定使用。
	 * 返回数组每项为 {x, y, z}，顺序：后左、后右、前左、前右、中心。
	 */
	public static double[][] s1mtr$railSegmentCheckPoints(
			double rearAx, double rearAz, double rearBx, double rearBz,
			double frontAx, double frontAz, double frontBx, double frontBz,
			double rearY, double frontY
	) {
		// 每端两角点取中点 = 该端中轴点
		double rearX = (rearAx + rearBx) / 2.0;
		double rearZ = (rearAz + rearBz) / 2.0;
		double frontX = (frontAx + frontBx) / 2.0;
		double frontZ = (frontAz + frontBz) / 2.0;

		// 轨道走向（水平）与其法向（横向）
		double dx = frontX - rearX;
		double dz = frontZ - rearZ;
		double len = Math.sqrt(dx * dx + dz * dz);
		double lateralX, lateralZ;
		if (len > 1e-6) {
			lateralX = -dz / len;
			lateralZ = dx / len;
		} else {
			// 退化段（两端重合）：横向取固定 X 轴，保证仍有 4 个不同角点
			lateralX = 1.0;
			lateralZ = 0.0;
		}

		double lx = lateralX * RAIL_CORNER_LATERAL;
		double lz = lateralZ * RAIL_CORNER_LATERAL;

		return new double[][]{
				{rearX + lx, rearY, rearZ + lz},
				{rearX - lx, rearY, rearZ - lz},
				{frontX + lx, frontY, frontZ + lz},
				{frontX - lx, frontY, frontZ - lz},
				{(rearX + frontX) / 2.0, (rearY + frontY) / 2.0, (rearZ + frontZ) / 2.0}
		};
	}

	/** 把方块坐标打包为 long key。 */
	public static long s1mtr$packBlockPos(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38) | ((long) (y & 0xFFF) << 26) | (z & 0x3FFFFFF);
	}

	/**
	 * 车厢连接处剔除：连接点位于前后两节车厢之间，按水平距离找到最近的两节车厢，
	 * 只有这两节本帧都被剔除时才剔除连接处，避免单节剔除导致连接处悬空消失。
	 *
	 * @return true 表示本帧应剔除该连接处
	 */
	public boolean s1mtr$shouldCullConnection(double x, double z) {
		if (!S1mtrConfig.trainCullingEnabled()) {
			return false;
		}
		Long nearest = null, second = null;
		double d1 = Double.MAX_VALUE, d2 = Double.MAX_VALUE;
		for (Map.Entry<Long, int[]> entry : cullDecisions.entrySet()) {
			if (entry.getValue()[1] != frameId) {
				continue;
			}
			long key = entry.getKey();
			double[] anchor = carAnchors.get(key);
			if (anchor == null) {
				continue;
			}
			double dx = anchor[0] - x;
			double dz = anchor[2] - z;
			double dist = dx * dx + dz * dz;
			if (dist < d1) {
				d2 = d1; second = nearest;
				d1 = dist; nearest = key;
			} else if (dist < d2) {
				d2 = dist; second = key;
			}
		}
		if (nearest == null || second == null) {
			return false;
		}
		int[] a = cullDecisions.get(nearest);
		int[] b = cullDecisions.get(second);
		return a != null && a[0] == 1 && b != null && b[0] == 1;
	}

	/* ===== 4 档 part / bogie 级独立剔除 ===== */

	/**
	 * 取下一个 part 序号（每个 ModelPropertiesPart 渲染时调用一次）。
	 * 序号仅在一帧内有效，用于构造 part 级复合 key。
	 */
	public int s1mtr$nextPartIndex() {
		return framePartIndex++;
	}

	/** 复位 part 序号（帧清理时调用；clear 已复位，此口供 mixin 显式对齐）。 */
	public void s1mtr$resetPartIndex() {
		framePartIndex = 0;
	}

	/**
	 * part / bogie 独立延迟判定：连续全遮挡达到 {@link #OCCLUSION_DELAY_TICKS} 帧才剔除。
	 * 与车厢级 shouldCull 分开计数，避免 part 判定污染车厢判定。
	 *
	 * @param key      部件唯一 key（carKey 与 part/bogie 序号组合）
	 * @param visible  该部件检查点是否可见
	 * @return true 表示本帧应剔除该部件
	 */
	public boolean s1mtr$shouldCullSubPart(long key, boolean visible) {
		int[] state = subPartOcclusion.computeIfAbsent(key, k -> new int[2]);
		state[1] = frameId;
		if (visible) {
			state[0] = 0;
			return false;
		}
		state[0]++;
		boolean cull = state[0] >= OCCLUSION_DELAY_TICKS;
		if (cull) {
			frameSubPartsCulled++;
		}
		return cull;
	}

	/** 统计一个 4 档 part 剔除（在 mixin 判定剔除时调用，与 shouldCullSubPart 二选一）。 */
	public void s1mtr$countSubPartCulled() {
		frameSubPartsCulled++;
	}

	/**
	 * 计算 part 包围盒中心的世界坐标。
	 * <p>
	 * MTR 渲染链：先以车厢锚点平移，再绕 Y(yaw+π) → X(pitch+π) → Z(roll) 旋转，
	 * 最后按 part 局部 (x,y,z) 平移。partDetails.box 已烘焙局部偏移，其中心即
	 * 车厢局部坐标下的部件中心。此处用 head/tail 还原车厢水平朝向（yaw），
	 * 忽略通常很小的 pitch/roll，把局部中心旋转到世界。
	 *
	 * @param boxCenter 部件包围盒中心（车厢局部坐标，已含 addBox 烘焙的偏移）
	 * @param anchorX   车厢渲染锚点世界 X（initialTranslateX，未加 2Y）
	 * @param anchorY   车厢渲染锚点世界 Y（initialTranslateY，未加 2Y）
	 * @param anchorZ   车厢渲染锚点世界 Z（initialTranslateZ，未加 2Y）
	 * @param head      车厢头部 bogie 世界坐标
	 * @param tail      车厢尾部 bogie 世界坐标
	 * @return 世界坐标 {x, y, z}
	 */
	public static double[] s1mtr$partWorldCenter(
			double[] boxCenter, double anchorX, double anchorY, double anchorZ,
			Vector head, Vector tail
	) {
		if (boxCenter == null || head == null || tail == null) {
			return null;
		}
		double dx = tail.x() - head.x();
		double dz = tail.z() - head.z();
		double len = Math.sqrt(dx * dx + dz * dz);
		if (len <= 0.0) {
			return null;
		}
		// 车厢前向单位向量 (fx, fz)；水平右向 = (-fz, fx)
		double fx = dx / len;
		double fz = dz / len;
		// MTR rotateY(yaw+π) 后：局部 +Z → 车厢前向，局部 +X → 右向(符号由 flipped 处理，取绝对值定位即可)。
		// 局部中心 (lx, ly, lz) → 世界 = 车厢锚点 + 右向*lx + up*ly + 前向*lz
		double wx = anchorX + boxCenter[0] * (-fz) + boxCenter[2] * fx;
		double wz = anchorZ + boxCenter[0] * fx + boxCenter[2] * fz;
		return new double[]{wx, anchorY + boxCenter[1], wz};
	}

	/**
	 * 判断单个 part / bogie 检查点是否可见：视锥体与遮挡用同一个点，
	 * 与车厢级 isCarVisible 完全同口径，避免高等级下视锥体与遮挡判定不一致
	 * 导致列车在眼前凭空消失。
	 */
	public static boolean s1mtr$isSubPartVisible(
			MinecraftClient client, Camera camera, Vec3d camPos, double x, double y, double z
	) {
		return s1mtr$pointVisible(client, camera, camPos, x, y, z);
	}

	/**
	 * 车厢是否应被剔除（同一帧内对同一车厢只判定一次，结果缓存）。
	 * <p>
	 * MTR 车厢有两条渲染路径：优化模型路径（VehicleResource.queue → OptimizedRenderer，渲染车身主体）
	 * 与旧模型路径（ModelPropertiesPart.render，渲染门/显示屏等附属部件）。两条路径都会对本车厢
	 * 调用本方法；若各自累计 5 tick 计数，帧数会翻倍、延迟判定失准。因此按帧按车厢缓存
	 * 可见性判定与 shouldCull 结果，保证每帧只累计一次。
	 *
	 * @return true 表示本帧应剔除该车厢的全部渲染
	 */
	public boolean s1mtr$evaluateCar(
			MinecraftClient client, Camera camera, Vec3d camPos,
			long carKey, double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		int[] cached = cullDecisions.get(carKey);
		if (cached != null && cached[1] == frameId) {
			return cached[0] == 1;
		}
		boolean visible = isCarVisible(client, camera, camPos, cx, cy, cz,
				precision, carLength, carWidth, headPos, tailPos);
		boolean cull = s1mtr$shouldCull(carKey, visible);
		cullDecisions.put(carKey, new int[]{cull ? 1 : 0, frameId});
		if (cull) {
			frameCarsCulled++;
		}
		return cull;
	}

	/* ===== 冻结射线管理 ===== */

	/**
	 * 冻结当前所有车厢的几何快照 + 相机视点。会先清除上一次 freeze 的所有射线与订阅。
	 *
	 * @return 冻结的车厢数量
	 */
	public int s1mtr$freeze(MinecraftClient client, Vec3d camPos) {
		s1mtr$clearFreeze();
		if (client == null || camPos == null) {
			return 0;
		}

		frozenCamPos = camPos;
		frozenPrecision = S1mtrConfig.trainCullingPrecision();
		freezeActive = true;

		int carCount = 0;
		Iterator<VehicleExtension> it = MinecraftClientData.getInstance().vehicles.iterator();
		while (it.hasNext()) {
			VehicleExtension vehicle = it.next();
			try {
				ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
						vehicle.getVehicleCarsAndPositions();
				if (cars == null) {
					continue;
				}
				for (int i = 0; i < cars.size(); i++) {
					ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>> carEntry = cars.get(i);
					VehicleCar car = carEntry.left();
					ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> positions = carEntry.right();
					if (car == null || positions == null || positions.isEmpty()) {
						continue;
					}
					Vector headPos = positions.get(0).left();
					Vector tailPos = positions.get(positions.size() - 1).left();
					if (headPos == null || tailPos == null) {
						continue;
					}

					// 优先用渲染 mixin 缓存的真实渲染锚点（向上2格），保证与剔除计算完全一致；
					// 未渲染过的车厢 fallback 到 bogie 中点 +2
					double[] cachedAnchor = s1mtr$getCarAnchor(vehicle.getId(), i);
					double cx, cy, cz;
					if (cachedAnchor != null) {
						cx = cachedAnchor[0];
						cy = cachedAnchor[1];
						cz = cachedAnchor[2];
					} else {
						cx = (headPos.x() + tailPos.x()) / 2.0;
						cy = (headPos.y() + tailPos.y()) / 2.0 + 2.0;
						cz = (headPos.z() + tailPos.z()) / 2.0;
					}
					// 复制向量值作为快照，避免 MTR 后续帧复用对象导致几何漂移
					Vector head = new Vector(headPos.x(), headPos.y(), headPos.z());
					Vector tail = new Vector(tailPos.x(), tailPos.y(), tailPos.z());
					frozenRays.add(new FrozenRay(cx, cy, cz, car.getLength(), car.getWidth(), head, tail));
					carCount++;
				}
			} catch (Exception ignored) {
			}
		}

		lastFreezeCarCount = carCount;
		s1mtr$rebuildAll(client.world);
		return carCount;
	}

	/** 最近一次 freeze 冻结的车厢数。 */
	public int s1mtr$getLastFreezeCarCount() {
		return lastFreezeCarCount;
	}

	/** 清除所有冻结射线、相机视点与方块订阅。 */
	public void s1mtr$clearFreeze() {
		frozenRays.clear();
		blockSubscriptions.clear();
		frozenCamPos = null;
		freezeActive = false;
		frozenPrecision = -1;
		lastFreezeCarCount = 0;
	}

	/**
	 * 同步配置中的精度档位。精度变化时按当前配置重新生成检查点并重建订阅，
	 * 这样调试时改配置无需重新执行 /s1ray freeze。
	 */
	public void s1mtr$syncPrecision() {
		if (!freezeActive) {
			return;
		}
		int precision = S1mtrConfig.trainCullingPrecision();
		if (precision == frozenPrecision) {
			return;
		}
		frozenPrecision = precision;
		MinecraftClient client = MinecraftClient.getInstance();
		s1mtr$rebuildAll(client == null ? null : client.world);
	}

	/** 方块更新回调：重算所有订阅了该方块的射线。 */
	public void s1mtr$onBlockChanged(BlockPos pos) {
		if (!freezeActive || pos == null) {
			return;
		}
		List<FrozenRay> rays = blockSubscriptions.get(pos);
		if (rays == null || rays.isEmpty()) {
			return;
		}
		MinecraftClient client = MinecraftClient.getInstance();
		ClientWorld world = client == null ? null : client.world;
		if (world == null) {
			return;
		}
		for (FrozenRay ray : rays) {
			ray.computeSegments(world);
		}
	}

	/** 获取冻结射线列表（渲染器读取其 segments）。 */
	public List<FrozenRay> s1mtr$getFrozenRays() {
		return frozenRays;
	}

	/** 是否有活动冻结射线。 */
	public boolean s1mtr$isFreezeActive() {
		return freezeActive;
	}

	/** 重建所有射线的检查点、订阅与段。 */
	private void s1mtr$rebuildAll(ClientWorld world) {
		blockSubscriptions.clear();
		if (!freezeActive || frozenCamPos == null || world == null) {
			return;
		}
		for (FrozenRay ray : frozenRays) {
			ray.refreshCheckPoints(frozenPrecision);
			ray.refreshSubscriptions();
			for (BlockPos pos : ray.subscribedBlocks) {
				blockSubscriptions.computeIfAbsent(pos, k -> new ArrayList<>()).add(ray);
			}
			ray.computeSegments(world);
		}
	}

	/**
	 * 一条冻结的车厢射线：持有车厢几何快照，检查点与段按当前配置动态生成。
	 * 段格式 [x1,y1,z1,x2,y2,z2,color]，终点为首个不透明方块处（无阻挡则为冻结相机视点）。
	 */
	public static final class FrozenRay {
		final double camX, camY, camZ;
		final double cx, cy, cz;
		final double carLength, carWidth;
		final Vector head, tail;
		/** 列车前向单位向量（水平）：head→tail，与 /getcarpos 朝向口径一致。 */
		public final double frontDirX, frontDirZ;
		/** 车头端面中心世界坐标：锚点沿前向推 halfLen。 */
		public final double frontX, frontY, frontZ;

		final List<double[]> checkPoints = new ArrayList<>();
		final Set<BlockPos> subscribedBlocks = new HashSet<>();
		/** 当前渲染段：[x1,y1,z1,x2,y2,z2,r,g,b]，终点截断于阻挡方块。 */
		public final List<double[]> segments = new ArrayList<>();

		/** 车厢射线构造。 */
		FrozenRay(double cx, double cy, double cz, double carLength, double carWidth, Vector head, Vector tail) {
			Vec3d cam = TrainCullingService.get().frozenCamPos;
			this.camX = cam == null ? 0.0 : cam.x;
			this.camY = cam == null ? 0.0 : cam.y;
			this.camZ = cam == null ? 0.0 : cam.z;
			this.cx = cx;
			this.cy = cy;
			this.cz = cz;
			this.carLength = carLength;
			this.carWidth = carWidth;
			this.head = head;
			this.tail = tail;

			// 前向 = head→tail（positions.get(0)→末位），与 /getcarpos 朝向口径一致
			double hdx = head == null || tail == null ? 0.0 : tail.x() - head.x();
			double hdz = head == null || tail == null ? 0.0 : tail.z() - head.z();
			double hLen = Math.sqrt(hdx * hdx + hdz * hdz);
			if (hLen > 1e-6) {
				this.frontDirX = hdx / hLen;
				this.frontDirZ = hdz / hLen;
			} else {
				this.frontDirX = 0.0;
				this.frontDirZ = 0.0;
			}
			double halfLen = Math.max(0.0, carLength - CAR_LENGTH_INSET) / 2.0;
			this.frontX = cx + this.frontDirX * halfLen;
			this.frontY = cy;
			this.frontZ = cz + this.frontDirZ * halfLen;
		}

		/** 按档位动态生成检查点。 */
		void refreshCheckPoints(int precision) {
			checkPoints.clear();
			checkPoints.addAll(s1mtr$generateCheckPoints(cx, cy, cz, precision, carLength, carWidth, head, tail));
		}

		/** 收集检查点到冻结相机之间经过的所有方块，作为方块更新订阅区域。 */
		void refreshSubscriptions() {
			subscribedBlocks.clear();
			for (double[] p : checkPoints) {
				collectPath(p[0], p[1], p[2], subscribedBlocks);
			}
		}

		/**
		 * 重算每条检查点射线的截断终点与颜色。
		 * 被阻挡线为红色；未阻挡线按本车厢被阻挡比例从白色过渡到黄色（比例越高越黄）。
		 */
		void computeSegments(ClientWorld world) {
			segments.clear();
			int total = checkPoints.size();
			if (total == 0) {
				return;
			}

			// 先算出每条射线的终点与阻挡状态，暂存于 blockedFlags
			boolean[] blockedFlags = new boolean[total];
			double[][] endpoints = new double[total][3];
			int blockedCount = 0;
			int precision = S1mtrConfig.trainCullingPrecision();
			for (int idx = 0; idx < total; idx++) {
				double[] p = checkPoints.get(idx);
				RayOcclusion occ = s1mtr$traceRay(world, precision,
						p[0], p[1], p[2], camX, camY, camZ);
				blockedFlags[idx] = occ.blocked;
				endpoints[idx] = new double[]{occ.endX, occ.endY, occ.endZ};
				if (occ.blocked) {
					blockedCount++;
				}
			}

			// 白 -> 黄：R 保持 1，G 保持 1，B 从 1 降到 0；红单独留给被阻挡线
			double occlusionRatio = (double) blockedCount / total;
			for (int idx = 0; idx < total; idx++) {
				double[] p = checkPoints.get(idx);
				double[] e = endpoints[idx];
				float r, g, b;
				if (blockedFlags[idx]) {
					r = 1.0f; g = 0.0f; b = 0.0f;
				} else {
					r = 1.0f;
					g = 1.0f;
					b = (float) (1.0 - occlusionRatio);
				}
				segments.add(new double[]{p[0], p[1], p[2], e[0], e[1], e[2], r, g, b});
			}
		}

		/** 采样单个检查点到相机之间的方块（去重）。 */
		private void collectPath(double x, double y, double z, Set<BlockPos> out) {
			double dx = camX - x;
			double dy = camY - y;
			double dz = camZ - z;
			double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
			int steps = Math.max(1, Math.min(MAX_RAY_STEPS, (int) (len / RAY_STEP)));
			for (int i = 1; i < steps; i++) {
				out.add(BlockPos.ofFloored(
						x + dx * i / steps,
						y + dy * i / steps,
						z + dz * i / steps
				));
			}
		}
	}

	/** 车厢几何快照：头尾 bogie 位置、长度、宽度。 */
	public static final class CarGeometry {
		public final Vector head;
		public final Vector tail;
		public final double length;
		public final double width;

		CarGeometry(Vector head, Vector tail, double length, double width) {
			this.head = head;
			this.tail = tail;
			this.length = length;
			this.width = width;
		}
	}

	/**
	 * 从 MTR 车辆中提取指定车厢的几何（头尾 bogie、长度、宽度）。
	 * 供两条渲染路径共用，避免各自重复实现产生口径差异。
	 */
	public static CarGeometry s1mtr$getCarGeometry(VehicleExtension vehicle, int carNumber) {
		if (vehicle == null) {
			return null;
		}
		try {
			ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
					vehicle.getVehicleCarsAndPositions();
			if (cars == null || carNumber < 0 || carNumber >= cars.size()) {
				return null;
			}
			ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>> entry = cars.get(carNumber);
			VehicleCar car = entry.left();
			ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> positions = entry.right();
			if (car == null || positions == null || positions.isEmpty()) {
				return null;
			}
			Vector head = positions.get(0).left();
			Vector tail = positions.get(positions.size() - 1).left();
			if (head == null || tail == null) {
				return null;
			}
			return new CarGeometry(head, tail, car.getLength(), car.getWidth());
		} catch (Exception ignored) {
			return null;
		}
	}

	/**
	 * 玩家是否正乘坐指定列车。MTR 的乘坐状态由 {@link VehicleRidingMovement} 维护。
	 */
	public static boolean s1mtr$isRiding(VehicleExtension vehicle) {
		if (vehicle == null) {
			return false;
		}
		try {
			return VehicleRidingMovement.isRiding(vehicle.getId());
		} catch (Throwable ignored) {
			return false;
		}
	}

	/**
	 * 玩家在指定列车上所处的车厢号；未乘坐该列车返回 -1。
	 */
	public static int s1mtr$getRidingCarNumber(VehicleExtension vehicle) {
		if (vehicle == null) {
			return -1;
		}
		try {
			IntObjectImmutablePair<ObjectObjectImmutablePair<Vector3d, Double>> riding =
					VehicleRidingMovement.getRidingVehicleCarNumberAndOffset(vehicle.getId());
			return riding == null ? -1 : riding.leftInt();
		} catch (Throwable ignored) {
			return -1;
		}
	}

	/** 当前是否第一人称视角。 */
	public static boolean s1mtr$isFirstPerson() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.options == null) {
			return false;
		}
		try {
			return client.options.getPerspective() == Perspective.FIRST_PERSON;
		} catch (Throwable ignored) {
			return false;
		}
	}

	/**
	 * 取得车厢渲染锚点的世界坐标（+2Y）。
	 * <p>
	 * 非乘坐列车：直接读 {@code initialTranslate}（MTR 以世界坐标渲染）。
	 * 乘坐列车：MTR 为避免远距离精度问题改用相对相机偏移，{@code initialTranslate} 恒为 0，
	 * 因此退化为用 bogie 几何中点 +2Y 推导世界坐标（与 freeze 的 fallback 同口径）。
	 */
	public static double[] s1mtr$resolveWorldAnchor(
			StoredMatrixTransformations st, VehicleExtension vehicle, int carNumber,
			double initialX, double initialY, double initialZ
	) {
		if (st != null && st.useDefaultOffset) {
			return new double[]{initialX, initialY + 2.0, initialZ};
		}
		CarGeometry geometry = s1mtr$getCarGeometry(vehicle, carNumber);
		if (geometry == null || geometry.head == null || geometry.tail == null) {
			return null;
		}
		return new double[]{
				(geometry.head.x() + geometry.tail.x()) / 2.0,
				(geometry.head.y() + geometry.tail.y()) / 2.0 + 2.0,
				(geometry.head.z() + geometry.tail.z()) / 2.0
		};
	}

	/**
	 * 判断给定点是否被遮挡：从该点向摄像机的反向射线被不透明方块阻挡返回 true。
	 * 供剔除逻辑计算每个检查点的遮挡状态。
	 */
	public static boolean s1mtr$isPointOccluded(MinecraftClient client, Camera camera, Vec3d camPos,
												double x, double y, double z) {
		return !s1mtr$pointVisible(client, camera, camPos, x, y, z);
	}

	/**
	 * 判断指定车厢是否可见（应被渲染）。
	 * <p>
	 * 按档位生成检查点，任一检查点在视锥体内且未被不透明方块遮挡，则车厢可见。
	 */
	public static boolean isCarVisible(
			MinecraftClient client, Camera camera, Vec3d camPos,
			double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		if (client == null || camera == null || camPos == null) {
			return true;
		}

		return s1mtr$anyPointVisible(client, camera, camPos,
				s1mtr$generateCheckPoints(cx, cy, cz, precision, carLength, carWidth, headPos, tailPos),
				s1mtr$carRadius(carLength, carWidth));
	}

	/**
	 * 按档位生成检查点列表，供 {@link #isCarVisible} 和冻结射线复用。
	 * <p>
	 * MTR 提供的 bogie 坐标是转向架实际位置，位于车厢内部、距两端各有一段距离，
	 * 因此只用于确定车厢轴向；车厢端点必须按 {@code carLength} 从渲染锚点向两侧推算。
	 * 直接用转向架坐标当端点会漏掉车厢端部，玩家只看到车头/车尾时整节被剔除。
	 */
	public static ObjectArrayList<double[]> s1mtr$generateCheckPoints(
			double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		ObjectArrayList<double[]> checkPoints = new ObjectArrayList<>();
		// 1档：车厢中心（渲染锚点向上2格）
		checkPoints.add(new double[]{cx, cy, cz});

		if (precision < 2 || headPos == null || tailPos == null) {
			return checkPoints;
		}

		double hdx = tailPos.x() - headPos.x();
		double hdz = tailPos.z() - headPos.z();
		double hLen = Math.sqrt(hdx * hdx + hdz * hdz);
		if (hLen <= 0.0) {
			return checkPoints;
		}
		double ux = hdx / hLen;
		double uz = hdz / hLen;
		// 检查点总长减 0.5 格，两端各向内 0.25 格
		double halfLen = Math.max(0.0, carLength - CAR_LENGTH_INSET) / 2.0;
		double rx = -uz; // 水平右向量 = 前向 × 上方向
		double rz = ux;

		// 2档：车厢真实两端，按长度从渲染锚点推算（转向架在车厢内部，不能当端点）
		double hx = cx + ux * halfLen, hz = cz + uz * halfLen;
		double tx = cx - ux * halfLen, tz = cz - uz * halfLen;
		checkPoints.add(new double[]{hx, cy, hz});
		checkPoints.add(new double[]{tx, cy, tz});

		if (precision >= 3) {
			// 3档：每个端面 4 个角点（横向 ±1.25，高度 cy+1.5 / cy-1.0），共 8 个角点；
			// 端面中轴沿用 2 档的点，不再额外重复。
			addEndCorners(checkPoints, hx, cy, hz, rx, rz);
			addEndCorners(checkPoints, tx, cy, tz, rx, rz);
		}

		if (precision >= 4) {
			// 4档：沿车长的纵向中轴截面上放 4 个点（2×2），车长/高度都取中间 1/3 段两端。
			// 车长 ±halfLen/3（全长 ±1/6）、高度 ±DEFAULT_HEIGHT/6（车厢高 3 → ±0.5），横向在中轴。
			// 点贴近车厢几何中心：墙中间挖洞时视线能穿过洞看到车身，避免整节被误剔除。
			double along = halfLen / 3.0;
			double vertical = DEFAULT_HEIGHT / 6.0;
			checkPoints.add(new double[]{cx + ux * along, cy + vertical, cz + uz * along});
			checkPoints.add(new double[]{cx + ux * along, cy - vertical, cz + uz * along});
			checkPoints.add(new double[]{cx - ux * along, cy + vertical, cz - uz * along});
			checkPoints.add(new double[]{cx - ux * along, cy - vertical, cz - uz * along});
		}

		return checkPoints;
	}

	/**
	 * 对给定检查点列表执行可见性判断：任一点可见则返回 true。
	 */
	private static boolean s1mtr$anyPointVisible(
			MinecraftClient client, Camera camera, Vec3d camPos,
			ObjectArrayList<double[]> checkPoints, double carRadius
	) {
		for (double[] p : checkPoints) {
			if (s1mtr$pointVisible(client, camera, camPos, p[0], p[1], p[2], carRadius)) {
				return true;
			}
		}
		return false;
	}

	/** 在端面生成4个角点：横向 ±1.5、高度 cy+1.5 / cy-0.5。 */
	private static void addEndCorners(ObjectArrayList<double[]> result,
									 double x, double y, double z,
									 double rx, double rz) {
		double upperY = y + CORNER_UPPER_Y;
		double lowerY = y + CORNER_LOWER_Y;
		result.add(new double[]{x + rx * CORNER_LATERAL, upperY, z + rz * CORNER_LATERAL});
		result.add(new double[]{x - rx * CORNER_LATERAL, upperY, z - rz * CORNER_LATERAL});
		result.add(new double[]{x + rx * CORNER_LATERAL, lowerY, z + rz * CORNER_LATERAL});
		result.add(new double[]{x - rx * CORNER_LATERAL, lowerY, z - rz * CORNER_LATERAL});
	}

	/** 车厢包围球半径，作为视锥判定的角半径裕量来源。 */
	private static double s1mtr$carRadius(double carLength, double carWidth) {
		double halfLen = (carLength > 0.0 ? carLength : 0.0) / 2.0;
		double halfW = (carWidth > 0.0 ? carWidth : DEFAULT_WIDTH) / 2.0;
		double halfH = DEFAULT_HEIGHT / 2.0;
		return Math.sqrt(halfLen * halfLen + halfW * halfW + halfH * halfH);
	}

	/**
	 * 单个方块对射线的遮挡量（0 = 不遮挡，1 = 完全遮挡）。
	 * <ul>
	 *   <li>{@link S1mtrBlockTags#NO_RAY_OCCLUSION} 标签方块（MTR 屏蔽门/站牌等）：
	 *       不阻挡射线，零遮挡（0.0）</li>
	 *   <li>完全不透明方块：立即完全遮挡（1.0）</li>
	 *   <li>普通玻璃 / 玻璃板：完整透光，零遮挡（0.0）</li>
	 *   <li>染色玻璃及其他可透光方块（冰、树叶、半砖等）：半遮挡，
	 *       每层贡献 {@code 1.0 / precision}——1 档 1 层即遮挡，4 档需 4 层</li>
	 * </ul>
	 */
	private static double s1mtr$blockOcclusion(BlockState state, int precision) {
		if (state.isAir()) {
			return 0.0;
		}
		net.minecraft.block.Block block = state.getBlock();
		// MTR 屏蔽门/站牌等特殊方块：由标签标记，射线直接穿过，不参与遮挡。
		if (state.isIn(S1mtrBlockTags.NO_RAY_OCCLUSION)) {
			return 0.0;
		}
		if (block == Blocks.GLASS || block == Blocks.GLASS_PANE) {
			return 0.0;
		}
		if (state.isOpaque()) {
			return 1.0;
		}
		return 1.0 / Math.max(1, precision);
	}

	/** 射线遮挡采样结果。 */
	private static final class RayOcclusion {
		final boolean blocked;
		final double endX, endY, endZ;
		final double accumulated;

		RayOcclusion(boolean blocked, double ex, double ey, double ez, double accumulated) {
			this.blocked = blocked;
			this.endX = ex;
			this.endY = ey;
			this.endZ = ez;
			this.accumulated = accumulated;
		}
	}

	/**
	 * 从检查点向相机追踪射线并累积方块遮挡量。
	 * 步长 0.5 会重复采样同一方块，按 BlockPos 去重后再计入层数。
	 */
	private static RayOcclusion s1mtr$traceRay(ClientWorld world, int precision,
											 double x, double y, double z,
											 double camX, double camY, double camZ) {
		double dx = camX - x;
		double dy = camY - y;
		double dz = camZ - z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
		// 步长随距离放大：近距离保持 0.5 格精度，远距离最多 MAX_RAY_STEPS 步。
		int steps = Math.max(1, Math.min(MAX_RAY_STEPS, (int) (len / RAY_STEP)));
		double accumulated = 0.0;
		// 跳过起点所在方块：装饰物件的检查点在自身方块中心，若计入自身会被误判为全遮挡。
		BlockPos originPos = BlockPos.ofFloored(x, y, z);
		BlockPos lastPos = null;
		for (int i = 1; i < steps; i++) {
			double sx = x + dx * i / steps;
			double sy = y + dy * i / steps;
			double sz = z + dz * i / steps;
			BlockPos pos = BlockPos.ofFloored(sx, sy, sz);
			if (pos.equals(originPos) || pos.equals(lastPos)) {
				continue;
			}
			lastPos = pos;
			double occ = s1mtr$blockOcclusion(world.getBlockState(pos), precision);
			if (occ <= 0.0) {
				continue;
			}
			accumulated += occ;
			if (accumulated >= 1.0) {
				return new RayOcclusion(true, sx, sy, sz, 1.0);
			}
		}
		return new RayOcclusion(false, camX, camY, camZ, Math.min(1.0, accumulated));
	}

	/**
	 * 判断给定点是否可见：在视锥体内且从该点向摄像机的反向射线未被不透明方块阻挡。
	 */
	private static boolean s1mtr$pointVisible(MinecraftClient client, Camera camera, Vec3d camPos,
											  double x, double y, double z) {
		return s1mtr$pointVisible(client, camera, camPos, x, y, z, 0.0, true);
	}

	private static boolean s1mtr$pointVisible(MinecraftClient client, Camera camera, Vec3d camPos,
											  double x, double y, double z, double carRadius) {
		return s1mtr$pointVisible(client, camera, camPos, x, y, z, carRadius, true);
	}

	private static boolean s1mtr$pointVisible(MinecraftClient client, Camera camera, Vec3d camPos,
											  double x, double y, double z, double carRadius, boolean includeFrustum) {
		if (includeFrustum && !s1mtr$inFrustum(camera, x, y, z, carRadius)) {
			return false;
		}

		// 摄像头处于方块内部时，射线末端必然落在相机所在方块，
		// 遮挡判定会把视野内的列车误剔除。此时只保留视锥体剔除，跳过遮挡。
		if (client.world != null) {
			BlockPos camBlock = BlockPos.ofFloored(camPos.x, camPos.y, camPos.z);
			if (!client.world.getBlockState(camBlock).isAir()) {
				return true;
			}
		}

		double dx = camPos.x - x;
		double dy = camPos.y - y;
		double dz = camPos.z - z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);

		if (len <= 0.0) {
			return true;
		}

		if (len > Math.sqrt(CULL_DIST_SQ)) {
			return false;
		}

		RayOcclusion occ = s1mtr$traceRay(client.world, S1mtrConfig.trainCullingPrecision(),
				x, y, z, camPos.x, camPos.y, camPos.z);
		return !occ.blocked;
	}

	/**
	 * 视锥判定：优先使用游戏当前帧的真实 {@link Frustum}，按其 AABB 判定口径检查
	 * 以检查点为中心、半径 carRadius 的包围盒。
	 * <p>
	 * 这样与区块/实体的视锥剔除完全一致：宽屏下水平半 FOV 大于垂直半 FOV，
	 * 旧实现只用「垂直半 FOV + 固定裕量」的圆锥近似，屏幕左右边缘仍可见的列车会被提前剔除。
	 * 仅在拿不到视锥（首帧或非渲染线程）时回退到圆锥近似。
	 */
	private static boolean s1mtr$inFrustum(Camera camera, double x, double y, double z, double carRadius) {
		Frustum frustum = s1mtr$currentFrustum();
		if (frustum != null) {
			// 真实视锥按屏幕边缘精确裁切，车厢几何由多个检查点覆盖；
			// 不能再按整节车厢半径膨胀每个点，否则 AABB 几乎总是与视锥相交，剔除永远不触发。
			// 仅保留 0.05 格补偿浮点误差。
			double r = 0.05;
			// Frustum 的 setPosition 已设为相机位置，isVisible(Box) 直接接收世界坐标。
			return frustum.isVisible(new Box(x - r, y - r, z - r, x + r, y + r, z + r));
		}

		Vec3d camPos = camera.getPos();
		double dx = x - camPos.x;
		double dy = y - camPos.y;
		double dz = z - camPos.z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (len <= 0.0) {
			return true;
		}

		float yaw = camera.getYaw();
		float pitch = camera.getPitch();

		double dirX = -Math.sin(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch));
		double dirY = -Math.sin(Math.toRadians(pitch));
		double dirZ = Math.cos(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch));

		double cosAngle = (dirX * dx + dirY * dy + dirZ * dz) / len;

		double angularMargin = Math.toDegrees(Math.atan2(carRadius, len));
		double halfFov = Math.min(MAX_HALF_FOV_DEG,
				clientFovDeg() / 2.0 + FRUSTUM_MARGIN_DEG + angularMargin);
		return cosAngle >= Math.cos(Math.toRadians(halfFov));
	}

	/** 取当前帧视锥；不可用时返回 null，调用方回退到圆锥近似。 */
	private static Frustum s1mtr$currentFrustum() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.worldRenderer == null) {
			return null;
		}
		try {
			return ((top.s1metro.s1mtr.mixin.client.WorldRendererAccessor) client.worldRenderer).s1mtr$getFrustum();
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** 读取客户端 FOV 设置（度）；读取失败时回退默认 70°。 */
	private static double clientFovDeg() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.options == null) {
			return DEFAULT_HALF_FOV_DEG * 2.0;
		}
		try {
			Integer fov = client.options.getFov().getValue();
			if (fov != null && fov >= 30 && fov <= 110) {
				return fov;
			}
		} catch (Throwable ignored) {
		}
		return DEFAULT_HALF_FOV_DEG * 2.0;
	}

	private static final class Holder {
		private static final TrainCullingService INSTANCE = new TrainCullingService();
	}
}
