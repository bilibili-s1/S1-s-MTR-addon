package top.s1metro.s1mtr.service;

import org.joml.Matrix4f;
import org.mtr.mapping.mapper.GraphicsHolder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 动态文字/贴图的真实渲染平面采样。
 * <p>
 * MTR 的铁路标牌、PIDS、站名、路线牌等最终都走
 * {@code GraphicsHolder.drawTextureInWorld(x1..z4, direction, color, light)}，
 * 四个角点的局部坐标经 {@code matrixStack.peek().getPositionMatrix()} 变成相机相对世界坐标。
 * <p>
 * <b>归属（不再按距离猜）</b>：
 * <ul>
 *   <li>延迟渲染（MainRenderer 队列）：由 {@code StoredMatrixTransformations.transform} 入口的
 *       {@code initialTranslate} 锚点精确解析所属装饰方块，压入上下文栈，期间所有贴图采样直接归属它；</li>
 *   <li>即时渲染（方块实体 render 内直接画）：由 DecorationCullMixin 在调用原渲染前压入当前方块 key；</li>
 *   <li>车辆/电梯/界面等其它 MTR 贴图没有上述上下文，一律忽略（此前按最近目标 9 格归属，
 *       会把列车的贴图误算到附近标牌上，线框就画到列车/半空去了）。</li>
 * </ul>
 * 缓存跨帧保留：装饰被剔除/深度模式隐藏导致本帧没有绘制时，仍沿用上一帧采到的平面，
 * 并继承当前剔除状态着色。
 */
public final class TextureWireframeService {

	/** 无归属目标哨兵（packBlockPos 结果恒为非负，不会冲突）。 */
	public static final long NO_TARGET = Long.MIN_VALUE;

	/** 锚点解析：水平容差（格，方块锚点 pos+0.5）与垂直容差（兼容 pos+0.5 / pos+0.53125 等）。 */
	private static final double ANCHOR_HORIZ_EPS = 0.75;
	private static final double ANCHOR_VERT_EPS = 1.6;
	/** 无上下文兜底：贴图中心距目标中心的极紧半径（格）。 */
	private static final double FALLBACK_RADIUS = 0.75;
	/** 超过该帧数未再渲染的装饰目标/平面缓存视为失效。 */
	private static final int TARGET_TTL_FRAMES = 120;
	/** 单块装饰每帧最多累计的贴图四边形数，防异常绘制撑爆缓存。 */
	private static final int MAX_QUADS_PER_TARGET = 1024;
	/** 单个贴图四边形（合并后的平面）单侧最大尺寸（格）：正常标牌/站名远小于此，超过视为错归。 */
	private static final double MAX_PLANE_EXTENT = 6.0;
	/** 贴图四边形中心距所属方块锚点的最大水平距离（格）：超出说明归属错了（如列车/邻近物件）。 */
	private static final double MAX_PLANE_DIST = 4.5;
	/** 垂直方向放宽（站名牌可带上抬 yOffset）。 */
	private static final double MAX_PLANE_DIST_VERTICAL = 6.0;
	/** 平面合并容差：法线点积阈值与沿法线的层间距（格，含文字/图标相对底板的微小偏移）。 */
	private static final double NORMAL_MERGE_DOT = 0.98;
	private static final double PLANE_MERGE_OFFSET = 0.35;

	private static final class Target {
		final long key;
		/** 锚点（可随手动偏移变化，登记时同步更新）。 */
		double x, y, z;
		final String rendererName;
		int lastSeenFrame;

		Target(long key, double x, double y, double z, String rendererName, int lastSeenFrame) {
			this.key = key;
			this.x = x;
			this.y = y;
			this.z = z;
			this.rendererName = rendererName;
			this.lastSeenFrame = lastSeenFrame;
		}
	}

	private static final class RawPlane {
		int serial = -1;
		final List<double[][]> quads = new ArrayList<>();
		List<double[][]> merged;
	}

	/** 延迟渲染锚点上下文：所属 GraphicsHolder + transform push 后的矩阵栈深度。 */
	private static final class AnchorCtx {
		final GraphicsHolder holder;
		final int depth;
		final long key;

		AnchorCtx(GraphicsHolder holder, int depth, long key) {
			this.holder = holder;
			this.depth = depth;
			this.key = key;
		}
	}

	/** 装饰方块（key = packBlockPos）→ 采样目标；跨帧保留。 */
	private static final Map<Long, Target> targets = new HashMap<>();
	/** 装饰方块 → 本帧/最近一次实际渲染的贴图四边形缓存。 */
	private static final Map<Long, RawPlane> planes = new HashMap<>();

	/** 延迟渲染锚点栈（渲染线程单线程执行，按帧清理防泄漏）。 */
	private static final ThreadLocal<ArrayDeque<AnchorCtx>> anchorStack = ThreadLocal.withInitial(ArrayDeque::new);
	/** 方块实体即时渲染中的当前目标 key。 */
	private static final ThreadLocal<Long> immediateKey = new ThreadLocal<>();
	private static int lastSeenSerial = -1;

	private TextureWireframeService() {
	}

	/**
	 * 按帧重置采样上下文：帧号变化时清空延迟锚点栈与即时渲染 key。
	 * <p>
	 * 必须在压入锚点/登记目标/截获贴图之前调用。此前只在 capturePlane 内清理，
	 * 会导致每帧第一个延迟渲染 lambda 在 transform 刚压入锚点后又被清空——
	 * 宽幅背景贴图（如铁路标牌的黑色底板，跨多格、中心远离方块实体锚点）
	 * 因此被丢弃，只剩靠近锚点的文字平面。
	 */
	public static void s1mtr$syncFrame(int serial) {
		if (serial != lastSeenSerial) {
			lastSeenSerial = serial;
			anchorStack.get().clear();
			immediateKey.remove();
		}
	}

	/** 装饰渲染入口登记目标位置，供延迟渲染锚点解析归属。 */
	public static void s1mtr$registerTarget(long key, double x, double y, double z, String rendererName) {
		final int serial = DepthCullingService.get().s1mtr$frameSerial();
		s1mtr$syncFrame(serial);
		Target t = targets.get(key);
		if (t == null) {
			targets.put(key, new Target(key, x, y, z, rendererName, serial));
		} else {
			t.lastSeenFrame = serial;
			// 锚点可能随手动偏移/支架高度变化：始终同步，保证贴图/模型归属判定准确
			if (t.x != x || t.y != y || t.z != z) {
				t.x = x;
				t.y = y;
				t.z = z;
			}
		}
	}

	/**
	 * 该方块是否存在有效登记目标（最近仍在渲染）。供"渲染变换锚点 → 所属方块"的 O(1) 反查使用。
	 */
	public static boolean s1mtr$hasTarget(long key) {
		final Target t = targets.get(key);
		if (t == null) {
			return false;
		}
		final int serial = DepthCullingService.get().s1mtr$frameSerial();
		return serial - t.lastSeenFrame <= TARGET_TTL_FRAMES;
	}

	/** 调试用：取目标方块登记的渲染器类名。 */
	public static String s1mtr$getTargetRendererName(long key) {
		final Target t = targets.get(key);
		return t == null ? "?" : t.rendererName;
	}

	/**
	 * 由延迟渲染锚点（StoredMatrixTransformations.initialTranslate）解析所属装饰方块 key。
	 * 要求目标水平位置近似等于锚点（方块中心 pos+0.5）且垂直相距不超过 1.6 格；
	 * 车辆等移动对象锚点几乎不可能同时满足，从而被排除。
	 */
	public static long s1mtr$resolveAnchorKey(double ax, double ay, double az) {
		if (targets.isEmpty()) {
			return NO_TARGET;
		}
		final int serial = DepthCullingService.get().s1mtr$frameSerial();
		final int px = (int) Math.floor(ax);
		final int py = (int) Math.floor(ay);
		final int pz = (int) Math.floor(az);
		// MTR 装饰锚点水平方向恒为方块中心 pos+0.5：先查同一列（6 次 Map 查询），
		// 在列内选垂直距离最近的目标（同距优先锚点所在方块行本身），不能按固定顺序命中即返回：
		// PSD 门上下半格、顶盖与门扇上下相邻，锚点 y 差 0.5~1.5 格都落在 1.6 容差内，
		// 按顺序先查上方会把下半格几何归到上半格/顶盖上，导致盒过高、尺寸随动画变化。
		long bestKey = NO_TARGET;
		double bestVert = ANCHOR_VERT_EPS + 1.0e-9;
		boolean bestOwn = false;
		for (int dy = -2; dy <= 3; dy++) {
			final int by = py - dy;
			final Target t = targets.get(TrainCullingService.s1mtr$packBlockPos(px, by, pz));
			if (t == null || serial - t.lastSeenFrame > TARGET_TTL_FRAMES) {
				continue;
			}
			final double vert = Math.abs(ay - t.y);
			if (vert > bestVert + 1.0e-6) {
				continue;
			}
			final double ddx = ax - t.x;
			final double ddz = az - t.z;
			if (ddx * ddx + ddz * ddz > ANCHOR_HORIZ_EPS * ANCHOR_HORIZ_EPS + 1.0e-9) {
				continue;
			}
			final boolean own = by == py;
			if (bestKey == NO_TARGET || vert < bestVert - 1.0e-6
					|| (Math.abs(vert - bestVert) <= 1.0e-6 && own && !bestOwn)) {
				bestKey = t.key;
				bestVert = vert;
				bestOwn = own;
			}
		}
		if (bestKey != NO_TARGET) {
			return bestKey;
		}
		double bestD2 = ANCHOR_HORIZ_EPS * ANCHOR_HORIZ_EPS + 1.0e-9;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				for (int dy = -2; dy <= 3; dy++) {
					final Target t = targets.get(TrainCullingService.s1mtr$packBlockPos(px + dx, py - dy, pz + dz));
					if (t == null || serial - t.lastSeenFrame > TARGET_TTL_FRAMES) {
						continue;
					}
					if (Math.abs(ay - t.y) > ANCHOR_VERT_EPS) {
						continue;
					}
					final double ddx = ax - t.x;
					final double ddz = az - t.z;
					final double d2 = ddx * ddx + ddz * ddz;
					if (d2 <= bestD2) {
						bestD2 = d2;
						bestKey = t.key;
					}
				}
			}
		}
		return bestKey;
	}

	/**
	 * 手动平移到方块锚点的延迟渲染（如 PIDS 未走 StoredMatrixTransformations，直接在
	 * GraphicsHolder 上 {@code translate(pos - cameraPos + 0.5)}）归属解析：
	 * 只认“平移后世界位置正落在该方块自身锚点上”的目标（水平 0.05 格、垂直 1.0 格内），
	 * 且目标方块坐标必须是平移位置所在方块本身——轨道/节点等非装饰渲染同样会平移到
	 * 各自方块中心，但那些位置没有登记目标，从而不会被误归属到相邻装饰上。
	 */
	public static long s1mtr$resolveAnchorKeyTight(double ax, double ay, double az) {
		if (targets.isEmpty()) {
			return NO_TARGET;
		}
		final int serial = DepthCullingService.get().s1mtr$frameSerial();
		// +1e-4 抵消相机相对平移往返的浮点误差（整数坐标可能变成 63.999999999）
		final int px = (int) Math.floor(ax + 1.0e-4);
		final int py = (int) Math.floor(ay + 1.0e-4);
		final int pz = (int) Math.floor(az + 1.0e-4);
		final Target t = targets.get(TrainCullingService.s1mtr$packBlockPos(px, py, pz));
		if (t == null || serial - t.lastSeenFrame > TARGET_TTL_FRAMES) {
			return NO_TARGET;
		}
		if (Math.abs(ax - t.x) <= 0.05 && Math.abs(az - t.z) <= 0.05
				&& Math.abs(ay - t.y) <= 1.0) {
			return t.key;
		}
		return NO_TARGET;
	}

	/** 取某登记目标的锚点坐标（世界坐标），供顶点捕获上下文使用。 */
	public static boolean s1mtr$getTargetAnchor(long key, double[] out) {
		final Target t = targets.get(key);
		if (t == null || out == null || out.length < 3) {
			return false;
		}
		out[0] = t.x;
		out[1] = t.y;
		out[2] = t.z;
		return true;
	}

	public static void s1mtr$pushDeferredAnchor(GraphicsHolder holder, int depth, long key) {
		s1mtr$syncFrame(DepthCullingService.get().s1mtr$frameSerial());
		anchorStack.get().addLast(new AnchorCtx(holder, depth, key));
	}

	/** GraphicsHolder.pop 入口调用：矩阵栈深度回到记录值时弹出该锚点。 */
	public static void s1mtr$popDeferredAnchor(GraphicsHolder holder, int matrixPushes) {
		final ArrayDeque<AnchorCtx> stack = anchorStack.get();
		final AnchorCtx top = stack.peekLast();
		if (top != null && top.holder == holder && top.depth == matrixPushes) {
			stack.removeLast();
		}
	}

	public static void s1mtr$pushImmediateKey(long key) {
		s1mtr$syncFrame(DepthCullingService.get().s1mtr$frameSerial());
		immediateKey.set(key);
	}

	public static void s1mtr$clearImmediate() {
		immediateKey.remove();
	}

	/**
	 * 截获一次世界贴图绘制：把 4 个局部角点还原为世界坐标，按当前渲染上下文归属到装饰方块。
	 * 仅在调试线框开启时由 GraphicsHolder 混入调用。
	 * <p>
	 * 延迟锚点只在该 GraphicsHolder 自身处于锚点记录深度内时才生效，避免上一个未配对
	 * 弹出的锚点污染其它 GraphicsHolder（如列车等）的贴图采样。
	 */
	public static void s1mtr$capturePlane(GraphicsHolder holder, int matrixPushes, Matrix4f positionMatrix,
										  float x1, float y1, float z1,
										  float x2, float y2, float z2,
										  float x3, float y3, float z3,
										  float x4, float y4, float z4) {
		final DepthCullingService depth = DepthCullingService.get();
		final int serial = depth.s1mtr$frameSerial();
		s1mtr$syncFrame(serial);
		if (targets.isEmpty() || positionMatrix == null) {
			return;
		}
		final double[][] quad = new double[4][3];
		final double[] tmp = new double[3];
		final float[] xs = {x1, x2, x3, x4};
		final float[] ys = {y1, y2, y3, y4};
		final float[] zs = {z1, z2, z3, z4};
		double cx = 0.0, cy = 0.0, cz = 0.0;
		for (int i = 0; i < 4; i++) {
			if (!depth.s1mtr$viewToWorld(positionMatrix, xs[i], ys[i], zs[i], tmp)) {
				return;
			}
			quad[i][0] = tmp[0];
			quad[i][1] = tmp[1];
			quad[i][2] = tmp[2];
			cx += tmp[0];
			cy += tmp[1];
			cz += tmp[2];
		}
		cx *= 0.25;
		cy *= 0.25;
		cz *= 0.25;

		// 退化四边形（零面积）跳过
		final double[] n = quadNormal(quad);
		if (n == null) {
			return;
		}

		// 归属：同一 GraphicsHolder 的延迟锚点 > 方块实体即时渲染 > 极紧就近兜底
		long targetKey = NO_TARGET;
		final AnchorCtx top = anchorStack.get().peekLast();
		if (top != null && top.holder == holder && matrixPushes >= top.depth) {
			targetKey = top.key;
		} else {
			final Long imm = immediateKey.get();
			if (imm != null) {
				targetKey = imm;
			}
		}
		if (targetKey == NO_TARGET) {
			double bestD2 = FALLBACK_RADIUS * FALLBACK_RADIUS;
			for (Target t : targets.values()) {
				if (serial - t.lastSeenFrame > TARGET_TTL_FRAMES) {
					continue;
				}
				final double dx = cx - t.x;
				final double dy = cy - t.y;
				final double dz = cz - t.z;
				final double d2 = dx * dx + dy * dy + dz * dz;
				if (d2 <= bestD2) {
					bestD2 = d2;
					targetKey = t.key;
				}
			}
		}
		if (targetKey == NO_TARGET) {
			return;
		}

		// 错归/异常四边形过滤：非有限值、单侧过大（跨好几格）、离所属方块太远的贴图一律丢弃。
		// 这些四边形既不可能是该装饰的真实文字平面，又会在屏幕上画出"多余判定线"。
		final Target target = targets.get(targetKey);
		if (target != null && !s1mtr$planeSane(quad, cx, cy, cz, target)) {
			return;
		}

		final RawPlane raw = planes.computeIfAbsent(targetKey, k -> new RawPlane());
		if (raw.serial != serial) {
			raw.serial = serial;
			raw.quads.clear();
			raw.merged = null;
		}
		if (raw.quads.size() < MAX_QUADS_PER_TARGET) {
			raw.quads.add(quad);
			raw.merged = null;
		}
	}

	/** 取某装饰方块最近一次采样合并后的平面外框（每个元素为 4 个世界角点、按周界顺序）。 */
	public static List<double[][]> s1mtr$getPlanes(long key) {
		final RawPlane raw = planes.get(key);
		if (raw == null || raw.quads.isEmpty()) {
			return java.util.Collections.emptyList();
		}
		if (raw.merged == null) {
			raw.merged = mergeQuads(raw.quads);
		}
		return raw.merged;
	}

	/** 校验/清理已消失装饰的缓存（由装饰登记入口按需调用）。 */
	public static void s1mtr$prune(int serial) {
		if (targets.size() < 128) {
			return;
		}
		if (serial == lastPruneSerial) {
			return;
		}
		lastPruneSerial = serial;
		if (serial % 60 != 0) {
			return;
		}
		final Iterator<Map.Entry<Long, Target>> it = targets.entrySet().iterator();
		while (it.hasNext()) {
			final Map.Entry<Long, Target> e = it.next();
			if (serial - e.getValue().lastSeenFrame > TARGET_TTL_FRAMES) {
				it.remove();
				planes.remove(e.getKey());
			}
		}
	}

	private static int lastPruneSerial = Integer.MIN_VALUE;

	/**
	 * 贴图四边形是否可信：坐标有限、单侧尺寸不超过 {@link #MAX_PLANE_EXTENT}、
	 * 中心离所属方块锚点不超过 {@link #MAX_PLANE_DIST}。
	 */
	private static boolean s1mtr$planeSane(double[][] quad, double cx, double cy, double cz, Target target) {
		double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
		double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
		for (double[] p : quad) {
			for (double v : p) {
				if (!Double.isFinite(v)) {
					return false;
				}
			}
			if (p[0] < minX) minX = p[0];
			if (p[1] < minY) minY = p[1];
			if (p[2] < minZ) minZ = p[2];
			if (p[0] > maxX) maxX = p[0];
			if (p[1] > maxY) maxY = p[1];
			if (p[2] > maxZ) maxZ = p[2];
		}
		if (maxX - minX > MAX_PLANE_EXTENT || maxY - minY > MAX_PLANE_EXTENT || maxZ - minZ > MAX_PLANE_EXTENT) {
			return false;
		}
		return Math.abs(cx - target.x) <= MAX_PLANE_DIST
				&& Math.abs(cy - target.y) <= MAX_PLANE_DIST_VERTICAL
				&& Math.abs(cz - target.z) <= MAX_PLANE_DIST;
	}

	/** 四边形法线（单位向量）；退化返回 null。 */
	private static double[] quadNormal(double[][] q) {
		double e1x = q[1][0] - q[0][0], e1y = q[1][1] - q[0][1], e1z = q[1][2] - q[0][2];
		double e2x = q[3][0] - q[0][0], e2y = q[3][1] - q[0][1], e2z = q[3][2] - q[0][2];
		double nx = e1y * e2z - e1z * e2y;
		double ny = e1z * e2x - e1x * e2z;
		double nz = e1x * e2y - e1y * e2x;
		double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
		if (len < 1.0e-9) {
			return null;
		}
		return new double[]{nx / len, ny / len, nz / len};
	}

	private static final class Cluster {
		final double[] origin = new double[3];
		final double[] normal = new double[3];
		final double[] u = new double[3];
		final double[] v = new double[3];
		double minU = Double.POSITIVE_INFINITY, maxU = Double.NEGATIVE_INFINITY;
		double minV = Double.POSITIVE_INFINITY, maxV = Double.NEGATIVE_INFINITY;

		void include(double[] p) {
			final double rx = p[0] - origin[0], ry = p[1] - origin[1], rz = p[2] - origin[2];
			final double uu = rx * u[0] + ry * u[1] + rz * u[2];
			final double vv = rx * v[0] + ry * v[1] + rz * v[2];
			if (uu < minU) minU = uu;
			if (uu > maxU) maxU = uu;
			if (vv < minV) minV = vv;
			if (vv > maxV) maxV = vv;
		}
	}

	/**
	 * 把同一装饰的所有贴图四边形按共面聚类，每类求并集矩形：
	 * 标牌底板、图标、文字等在同一朝向平面上但各自成小四边形，
	 * 合并后得到包围全部实际贴图的一圈外框。
	 */
	private static List<double[][]> mergeQuads(List<double[][]> quads) {
		final List<Cluster> clusters = new ArrayList<>();
		for (double[][] q : quads) {
			final double[] n = quadNormal(q);
			if (n == null) {
				continue;
			}
			final double[] center = new double[]{
					(q[0][0] + q[1][0] + q[2][0] + q[3][0]) * 0.25,
					(q[0][1] + q[1][1] + q[2][1] + q[3][1]) * 0.25,
					(q[0][2] + q[1][2] + q[2][2] + q[3][2]) * 0.25
			};
			Cluster chosen = null;
			double bestDot = NORMAL_MERGE_DOT;
			for (Cluster c : clusters) {
				final double dot = c.normal[0] * n[0] + c.normal[1] * n[1] + c.normal[2] * n[2];
				if (dot < bestDot) {
					continue;
				}
				final double off = (center[0] - c.origin[0]) * c.normal[0]
						+ (center[1] - c.origin[1]) * c.normal[1]
						+ (center[2] - c.origin[2]) * c.normal[2];
				if (Math.abs(off) > PLANE_MERGE_OFFSET) {
					continue;
				}
				bestDot = dot;
				chosen = c;
			}
			if (chosen == null) {
				chosen = new Cluster();
				chosen.origin[0] = q[0][0];
				chosen.origin[1] = q[0][1];
				chosen.origin[2] = q[0][2];
				chosen.normal[0] = n[0];
				chosen.normal[1] = n[1];
				chosen.normal[2] = n[2];
				// u = 第一条边在平面内的单位向量（已垂直于 n）
				double ux = q[1][0] - q[0][0], uy = q[1][1] - q[0][1], uz = q[1][2] - q[0][2];
				final double dotUN = ux * n[0] + uy * n[1] + uz * n[2];
				ux -= n[0] * dotUN;
				uy -= n[1] * dotUN;
				uz -= n[2] * dotUN;
				double ul = Math.sqrt(ux * ux + uy * uy + uz * uz);
				if (ul < 1.0e-9) {
					continue;
				}
				ux /= ul;
				uy /= ul;
				uz /= ul;
				chosen.u[0] = ux;
				chosen.u[1] = uy;
				chosen.u[2] = uz;
				// v = n × u（右手系，平面内第二基）
				chosen.v[0] = n[1] * uz - n[2] * uy;
				chosen.v[1] = n[2] * ux - n[0] * uz;
				chosen.v[2] = n[0] * uy - n[1] * ux;
				clusters.add(chosen);
			}
			for (double[] p : q) {
				chosen.include(p);
			}
		}

		final List<double[][]> result = new ArrayList<>();
		for (Cluster c : clusters) {
			// 合并后平面单侧过大：说明该方块被错归了远处的贴图（如列车/邻接标牌），整类丢弃
			if (c.maxU - c.minU > MAX_PLANE_EXTENT || c.maxV - c.minV > MAX_PLANE_EXTENT) {
				continue;
			}
			double[][] rect = new double[4][3];
			final double[][] uv = {
					{c.minU, c.minV}, {c.maxU, c.minV}, {c.maxU, c.maxV}, {c.minU, c.maxV}
			};
			for (int i = 0; i < 4; i++) {
				final double uu = uv[i][0], vv = uv[i][1];
				rect[i][0] = c.origin[0] + c.u[0] * uu + c.v[0] * vv;
				rect[i][1] = c.origin[1] + c.u[1] * uu + c.v[1] * vv;
				rect[i][2] = c.origin[2] + c.u[2] * uu + c.v[2] * vv;
			}
			result.add(rect);
		}
		return result;
	}
}
