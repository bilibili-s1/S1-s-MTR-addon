package top.s1metro.s1mtr.service;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.mtr.core.data.VehicleCar;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.data.VehicleExtension;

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
 *   <li>3档：头部和尾部各取模型四个角上的4个点（共8个角点）</li>
 *   <li>4档：在3档8个角点之外，模型中均匀额外再取8个检查点，用于中央开孔墙剔除</li>
 * </ul>
 */
public final class TrainCullingService {

	private static final double CULL_DIST_SQ = 25000000.0;
	private static final double FRUSTUM_COS = Math.cos(Math.toRadians(35.0));
	private static final double DEFAULT_HEIGHT = 3.0;

	/** 全遮挡后延迟剔除的帧数，避免检查点在孔洞间快速移动导致列车闪现。 */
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
				+ " / subparts culled: " + frameSubPartsCulled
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

		s1mtr$rebuildAll(client.world);
		return carCount;
	}

	/** 清除所有冻结射线、相机视点与方块订阅。 */
	public void s1mtr$clearFreeze() {
		frozenRays.clear();
		blockSubscriptions.clear();
		frozenCamPos = null;
		freezeActive = false;
		frozenPrecision = -1;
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
	 * 一条冻结射线：持有车厢几何快照，检查点与段按当前配置动态生成。
	 * 段格式 [x1,y1,z1,x2,y2,z2,color]，终点为首个不透明方块处（无阻挡则为冻结相机视点）。
	 */
	public static final class FrozenRay {
		final double camX, camY, camZ;
		final double cx, cy, cz;
		final double carLength, carWidth;
		final Vector head, tail;

		final List<double[]> checkPoints = new ArrayList<>();
		final Set<BlockPos> subscribedBlocks = new HashSet<>();
		/** 当前渲染段：[x1,y1,z1,x2,y2,z2,r,g,b]，终点截断于阻挡方块。 */
		public final List<double[]> segments = new ArrayList<>();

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
		}

		/** 按精度重新生成检查点。 */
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
			for (int idx = 0; idx < total; idx++) {
				double[] p = checkPoints.get(idx);
				double dx = camX - p[0];
				double dy = camY - p[1];
				double dz = camZ - p[2];
				double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
				int steps = Math.max(1, (int) (len / RAY_STEP));
				double ex = camX, ey = camY, ez = camZ;
				boolean blocked = false;
				for (int i = 1; i < steps; i++) {
					double sx = p[0] + dx * i / steps;
					double sy = p[1] + dy * i / steps;
					double sz = p[2] + dz * i / steps;
					BlockPos pos = BlockPos.ofFloored(sx, sy, sz);
					if (world.getBlockState(pos).isOpaque()) {
						ex = sx;
						ey = sy;
						ez = sz;
						blocked = true;
						break;
					}
				}
				blockedFlags[idx] = blocked;
				endpoints[idx] = new double[]{ex, ey, ez};
				if (blocked) {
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
			int steps = Math.max(1, (int) (len / RAY_STEP));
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
				s1mtr$generateCheckPoints(cx, cy, cz, precision, carLength, carWidth, headPos, tailPos));
	}

	/**
	 * 按档位生成检查点列表，供 {@link #isCarVisible} 和冻结射线复用。
	 */
	public static ObjectArrayList<double[]> s1mtr$generateCheckPoints(
			double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		double height = DEFAULT_HEIGHT;
		ObjectArrayList<double[]> checkPoints = new ObjectArrayList<>();
		checkPoints.add(new double[]{cx, cy, cz}); // 1档：计算原点（中心 + Y偏移2）

		if (precision >= 2 && headPos != null && tailPos != null) {
			// 头尾点落在渲染锚点向上2格的水平面上（cy），水平位置取 bogie 头尾
			checkPoints.add(new double[]{headPos.x(), cy, headPos.z()});
			checkPoints.add(new double[]{tailPos.x(), cy, tailPos.z()});
		}

		if (precision >= 3 && headPos != null && tailPos != null) {
			addCornerPoints(checkPoints, headPos.x(), headPos.y(), headPos.z(),
					tailPos.x(), tailPos.y(), tailPos.z(), carWidth, height);
			addCornerPoints(checkPoints, tailPos.x(), tailPos.y(), tailPos.z(),
					headPos.x(), headPos.y(), headPos.z(), carWidth, height);
		}

		if (precision >= 4 && headPos != null && tailPos != null) {
			addCornerPoints(checkPoints, headPos.x(), headPos.y(), headPos.z(),
					tailPos.x(), tailPos.y(), tailPos.z(), carWidth, height);
			addCornerPoints(checkPoints, tailPos.x(), tailPos.y(), tailPos.z(),
					headPos.x(), headPos.y(), headPos.z(), carWidth, height);
			addUniformPoints(checkPoints, cx, cy, cz,
					headPos.x(), headPos.y(), headPos.z(),
					tailPos.x(), tailPos.y(), tailPos.z(),
					carLength, carWidth, height);
		}

		return checkPoints;
	}

	/**
	 * 对给定检查点列表执行可见性判断：任一点可见则返回 true。
	 */
	private static boolean s1mtr$anyPointVisible(
			MinecraftClient client, Camera camera, Vec3d camPos,
			ObjectArrayList<double[]> checkPoints
	) {
		for (double[] p : checkPoints) {
			if (s1mtr$pointVisible(client, camera, camPos, p[0], p[1], p[2])) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 在给定中心点处生成4个角点：沿车厢轴线方向的两端分别向左右（宽度）和上下（高度）偏移。
	 * {@code centerX,Y,Z} 是当前端点中心，{@code otherX,Y,Z} 是另一端点，用于计算轴线方向。
	 */
	private static void addCornerPoints(ObjectArrayList<double[]> result,
										double centerX, double centerY, double centerZ,
										double otherX, double otherY, double otherZ,
										double width, double height) {
		double dirX = otherX - centerX;
		double dirY = otherY - centerY;
		double dirZ = otherZ - centerZ;
		double dirLen = Math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
		if (dirLen <= 0.0) {
			return;
		}

		double ux = dirX / dirLen;
		double uy = dirY / dirLen;
		double uz = dirZ / dirLen;

		// 右方向 = 轴线方向 × 上方向(0,1,0)，即水平垂直于轴线
		double rx = -uz;
		double ry = 0.0;
		double rz = ux;
		double rLen = Math.sqrt(rx * rx + rz * rz);
		if (rLen > 0.0) {
			rx /= rLen;
			rz /= rLen;
		}

		double halfW = width / 2.0;
		double halfH = height / 2.0;

		// 4个角：±right * halfW ± up * halfH
		result.add(new double[]{centerX + rx * halfW, centerY + halfH, centerZ + rz * halfW});
		result.add(new double[]{centerX + rx * halfW, centerY - halfH, centerZ + rz * halfW});
		result.add(new double[]{centerX - rx * halfW, centerY + halfH, centerZ - rz * halfW});
		result.add(new double[]{centerX - rx * halfW, centerY - halfH, centerZ - rz * halfW});
	}

	/**
	 * 生成8个均匀分布的额外检查点，用于4档中央开孔墙剔除。
	 * 在车厢轴线上取4个位置（±L/4, ±L/8），每个位置上下各偏移 height/4。
	 */
	private static void addUniformPoints(ObjectArrayList<double[]> result,
										 double cx, double cy, double cz,
										 double hx, double hy, double hz,
										 double tx, double ty, double tz,
										 double carLength, double width, double height) {
		double dirX = tx - hx;
		double dirY = ty - hy;
		double dirZ = tz - hz;
		double dirLen = Math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
		if (dirLen <= 0.0) {
			return;
		}

		double ux = dirX / dirLen;
		double uy = dirY / dirLen;
		double uz = dirZ / dirLen;

		double quarterLen = carLength / 4.0;
		double eighthLen = carLength / 8.0;
		double[] offsets = {-quarterLen, -eighthLen, eighthLen, quarterLen};
		double quarterH = height / 4.0;

		for (double off : offsets) {
			double px = cx + ux * off;
			double py = cy + uy * off;
			double pz = cz + uz * off;
			result.add(new double[]{px, py + quarterH, pz});
			result.add(new double[]{px, py - quarterH, pz});
		}
	}

	/**
	 * 判断给定点是否可见：在视锥体内且从该点向摄像机的反向射线未被不透明方块阻挡。
	 */
	private static boolean s1mtr$pointVisible(MinecraftClient client, Camera camera, Vec3d camPos,
											  double x, double y, double z) {
		if (!s1mtr$inFrustum(camera, x - camPos.x, y - camPos.y, z - camPos.z)) {
			return false;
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

		int steps = Math.max(1, (int) (len / 0.5));
		double stepX = dx / steps;
		double stepY = dy / steps;
		double stepZ = dz / steps;

		for (int i = 1; i < steps; i++) {
			double sx = x + stepX * i;
			double sy = y + stepY * i;
			double sz = z + stepZ * i;
			BlockPos pos = BlockPos.ofFloored(sx, sy, sz);
			if (client.world.getBlockState(pos).isOpaque()) {
				return false;
			}
		}

		return true;
	}

	private static boolean s1mtr$inFrustum(Camera camera, double dx, double dy, double dz) {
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

		return cosAngle >= FRUSTUM_COS;
	}

	private static final class Holder {
		private static final TrainCullingService INSTANCE = new TrainCullingService();
	}
}
