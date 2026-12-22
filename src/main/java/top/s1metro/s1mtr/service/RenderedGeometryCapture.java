package top.s1metro.s1mtr.service;

import org.mtr.mapping.mapper.GraphicsHolder;
import top.s1metro.s1mtr.client.render.DecorationGeometryCache;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * 装饰物件真实渲染几何的顶点级自动捕获。
 * <p>
 * 目标：不再按渲染器类型硬编码几何尺寸（半尺寸估算盒、可动部件推算盒），而是直接记录
 * “这个方块实体实际画出来的顶点范围”，用真实渲染包围盒做遮挡剔除。
 * <p>
 * 捕获点：{@code VertexConsumer.vertex(double,double,double)}（所有贴图/文字绘制最终都会走到）
 * 与 {@code BufferBuilder.vertex(9 参)}(ModelPart 等模型绘制)。进入时坐标已变换到相机相对
 * 视空间，这里用 {@link DepthCullingService#s1mtr$viewToWorld(double,double,double,double[])}
 * 还原世界坐标后累计 AABB。
 * <p>
 * 归属上下文：
 * <ul>
 *   <li>方块实体即时渲染：{@code DecorationCullMixin} 在原 render 前压入当前方块 key，
 *       {@code GraphicsHolder.pop} 回落到 1 时清理；</li>
 *   <li>延迟渲染（{@code StoredMatrixTransformations.transform}）：按 initialTranslate 锚点解析
 *       所属方块，压入按「GraphicsHolder + 矩阵栈深度」配对的上下文栈；</li>
 *   <li>未走 StoredMatrixTransformations 的延迟渲染（如 PIDS 直接在 GraphicsHolder 上
 *       translate(pos - cameraPos + 0.5)）：在 {@code GraphicsHolder.translate} 里探测平移后的
 *       世界位置是否正好落在已登记方块中心（水平 0.05 格内），命中即临时压入上下文。</li>
 * </ul>
 * 性能：顶点钩子入口只做一次 {@link #s1mtr$ACTIVE} volatile 读，没有上下文时立即返回；
 * 上下文只在装饰渲染期间存在。
 * <p>
 * 提交：每个延迟 lambda 各自累计顶点 AABB，按方块按帧收集分件盒；提交时以体量最大的主几何分件
 * 为准，并入体量相近的主要分件与所有平面贴图分件，忽略门灯/门端框等小配件分件；每帧整体替换
 * 旧盒（可动几何自动跟随当前姿态）；过 {@link DecorationGeometryCache#s1mtr$sanitizeBox} 过滤；
 * 超过 600 帧未更新清除。
 */
public final class RenderedGeometryCapture {

	/** 顶点捕获快路径开关：存在渲染上下文时为 true（渲染线程单线程维护）。 */
	public static volatile boolean s1mtr$ACTIVE = false;

	/** 超过该帧数未再捕获/查询的盒视为失效。 */
	private static final int TTL_FRAMES = 600;
	/** 捕获盒外扩（格）：避免采样点正好压在几何表面导致边缘判定抖动。 */
	private static final double PAD = 0.02;
	/** 手动平移探测（PIDS 等）：水平必须正好落在方块中心（格）。 */
	private static final double PROBE_HORIZ_EPS = 0.05;
	/** 手动平移探测：垂直容差（兼容锚点 pos.y / pos.y+0.5 等）。 */
	private static final double PROBE_VERT_EPS = 1.0;

	/** 渲染归属上下文（对象池复用，避免每帧大量分配）；一个上下文对应一次延迟渲染 lambda 的顶点范围。 */
	private static final class Ctx {
		long key;
		GraphicsHolder holder;
		int depth;
		double ax, ay, az;
		/** 该上下文压入时是否处于阴影 pass：阴影 pass 顶点不参与捕获。 */
		boolean shadow;
		/** 该 lambda 本次累计的顶点世界 AABB。 */
		int serial = Integer.MIN_VALUE;
		boolean hasBox;
		double minX, minY, minZ, maxX, maxY, maxZ;

		void set(long key, GraphicsHolder holder, int depth, double ax, double ay, double az, boolean shadow) {
			this.key = key;
			this.holder = holder;
			this.depth = depth;
			this.ax = ax;
			this.ay = ay;
			this.az = az;
			this.shadow = shadow;
			this.serial = Integer.MIN_VALUE;
			this.hasBox = false;
		}
	}

	/** 每个装饰方块的捕获累计与已提交包围盒。 */
	private static final class Entry {
		/** 已提交的世界 AABB 列表：boxes[0] 为主几何盒，其余为灯/端框等独立配件盒（各自参与剔除判定）；null 表示尚未捕获到。 */
		double[][] boxes;
		int lastFrame;
		/** 当前帧号；与捕获时帧号不同则清空本帧分 lambda 盒列表。 */
		int accumSerial = Integer.MIN_VALUE;
		double ax, ay, az;
		/** 本帧该方块各延迟 lambda（或即时渲染）各自的顶点包围盒，提交时按主几何筛选合并。 */
		final java.util.ArrayList<double[]> frameBoxes = new java.util.ArrayList<>();
	}

	private static final ThreadLocal<ArrayDeque<Ctx>> deferredStack = ThreadLocal.withInitial(ArrayDeque::new);
	private static final ThreadLocal<ArrayDeque<Ctx>> ctxPool = ThreadLocal.withInitial(ArrayDeque::new);
	private static final ThreadLocal<Ctx> immediate = new ThreadLocal<>();
	private static final Map<Long, Entry> entries = new HashMap<>();
	private static final Set<Long> dirty = new HashSet<>();
	/** 顶点还原世界坐标的输出暂存（仅渲染线程串行使用）。 */
	private static final double[] vertexWorld = new double[3];
	private static int lastSyncSerial = Integer.MIN_VALUE;
	private static int lastCommitSerial = Integer.MIN_VALUE;
	private static int lastPruneSerial = Integer.MIN_VALUE;
	/** 是否处于 MainRenderer 延迟渲染 pass（PIDS 手动平移探测只在此期间进行）。 */
	private static volatile boolean inDeferredPass = false;
	/** 是否处于 StoredMatrixTransformations.transform 内部（其中的 translate 不做手动平移探测）。 */
	private static volatile boolean inStoredTransform = false;
	/** 诊断计数：每 180 帧在 debug 模式输出一次 [s1cap]，用于确认捕获链路断在哪一环。 */
	private static int statFrames, statImm, statAnchor, statAnchorMiss, statProbe, statCapCalls,
			statCapShadow, statAccum, statCommitOk, statCommitReject, statHit, statMiss, statLeak, statBoxLogs;

	private RenderedGeometryCapture() {
	}

	/** 是否需要捕获真实渲染几何（与 DecorationCullMixin 的启用条件一致）。 */
	public static boolean s1mtr$captureEnabled() {
		return S1mtrConfig.trainCullingEnabled() || S1mtrConfig.debugWorldMode();
	}

	public static void s1mtr$setDeferredPass(boolean active) {
		inDeferredPass = active;
	}

	public static void s1mtr$setInStoredTransform(boolean active) {
		inStoredTransform = active;
	}

	/** Iris 阴影状态查询方法缓存（反射一次，避免每次压栈都查找类）。 */
	private static Method irisShadowMethod;
	private static boolean shadowCheckLookedUp;
	/** 是否装有会复用主渲染管线做阴影 pass 的光影模组（Iris/Oculus/OptiFine）。 */
	private static boolean shadowModPresent;

	/**
	 * 阴影 pass 判定。
	 * <p>
	 * 不能直接用 MTR 的 {@code OptimizedRenderer.renderingShadows()}：它扫描调用栈，只要栈里出现
	 * 任何 {@code net.irisshaders} / {@code net.optifine} 类就返回 true，装了 Iris 时正常渲染也会被
	 * 误判成阴影 pass，导致所有顶点捕获被跳过（装饰全部拿不到自动包围盒）。
	 * 这里优先反射 Iris 的 {@code ShadowRenderingState.areShadowsCurrentlyBeingRendered()}（只在
	 * 阴影 pass 期间为 true）；取不到时再按“调用栈确实位于阴影渲染入口类”兜底。
	 * 没有装任何光影模组时（原版 / 仅 Sodium）不存在阴影 pass，直接返回 false，不扫调用栈。
	 */
	private static boolean s1mtr$isShadowPass() {
		if (!shadowCheckLookedUp) {
			shadowCheckLookedUp = true;
			try {
				irisShadowMethod = Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState")
						.getMethod("areShadowsCurrentlyBeingRendered");
			} catch (Throwable ignored) {
				irisShadowMethod = null;
			}
			boolean modPresent = irisShadowMethod != null;
			if (!modPresent) {
				try {
					modPresent = net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("iris")
							|| net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("oculus");
				} catch (Throwable ignored) {
				}
			}
			if (!modPresent) {
				try {
					Class.forName("net.optifine.shaders.ShadersRender");
					modPresent = true;
				} catch (Throwable ignored) {
				}
			}
			shadowModPresent = modPresent;
		}
		if (!shadowModPresent) {
			return false;
		}
		if (irisShadowMethod != null) {
			try {
				return Boolean.TRUE.equals(irisShadowMethod.invoke(null));
			} catch (Throwable ignored) {
			}
		}
		for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
			final String cn = frame.getClassName();
			if (cn.startsWith("net.irisshaders.iris.shadows.ShadowRenderer")
					|| cn.startsWith("net.optifine.shaders.ShadersRender")) {
				return true;
			}
		}
		return false;
	}

	/** 帧切换时清理渲染上下文栈（按帧清理防泄漏）。 */
	private static void s1mtr$syncFrame(int serial) {
		if (serial == lastSyncSerial) {
			return;
		}
		lastSyncSerial = serial;
		final ArrayDeque<Ctx> stack = deferredStack.get();
		final ArrayDeque<Ctx> pool = ctxPool.get();
		while (!stack.isEmpty()) {
			statLeak++;
			s1mtr$recycle(pool, stack.removeLast());
		}
		final Ctx imm = immediate.get();
		if (imm != null) {
			s1mtr$recycle(pool, imm);
			immediate.remove();
		}
		s1mtr$updateActive();
	}

	private static void s1mtr$recycle(ArrayDeque<Ctx> pool, Ctx ctx) {
		ctx.holder = null;
		ctx.key = 0L;
		if (pool.size() < 16) {
			pool.addLast(ctx);
		}
	}

	private static void s1mtr$updateActive() {
		s1mtr$ACTIVE = !deferredStack.get().isEmpty() || immediate.get() != null;
	}

	/** 方块实体即时渲染上下文（原 render 同步执行，期间捕获的顶点归属该方块）。 */
	public static void s1mtr$pushImmediate(long key, double ax, double ay, double az) {
		if (!s1mtr$captureEnabled()) {
			return;
		}
		s1mtr$syncFrame(DepthCullingService.get().s1mtr$frameSerial());
		Ctx ctx = immediate.get();
		if (ctx == null) {
			ctx = ctxPool.get().pollFirst();
			if (ctx == null) {
				ctx = new Ctx();
			}
			immediate.set(ctx);
		}
		ctx.set(key, null, 0, ax, ay, az, s1mtr$isShadowPass());
		statImm++;
		s1mtr$updateActive();
	}

	public static void s1mtr$clearImmediate() {
		final Ctx ctx = immediate.get();
		if (ctx == null) {
			return;
		}
		immediate.remove();
		s1mtr$flushCtx(ctx);
		s1mtr$recycle(ctxPool.get(), ctx);
		s1mtr$updateActive();
	}

	/** 延迟渲染锚点上下文（StoredMatrixTransformations.transform 入口压入，GraphicsHolder.pop 配对弹出）。 */
	public static void s1mtr$pushDeferredAnchor(GraphicsHolder holder, int depth, long key,
												double ax, double ay, double az) {
		if (!s1mtr$captureEnabled()) {
			return;
		}
		s1mtr$syncFrame(DepthCullingService.get().s1mtr$frameSerial());
		Ctx ctx = ctxPool.get().pollFirst();
		if (ctx == null) {
			ctx = new Ctx();
		}
		ctx.set(key, holder, depth, ax, ay, az, s1mtr$isShadowPass());
		deferredStack.get().addLast(ctx);
		statAnchor++;
		s1mtr$updateActive();
	}

	/** 供 transform 锚点解析统计未命中次数（诊断用）。 */
	public static void s1mtr$noteAnchorMiss() {
		statAnchorMiss++;
	}

	public static void s1mtr$popDeferredAnchor(GraphicsHolder holder, int matrixPushes) {
		final ArrayDeque<Ctx> stack = deferredStack.get();
		final Ctx top = stack.peekLast();
		if (top != null && top.holder == holder && top.depth == matrixPushes) {
			stack.removeLast();
			s1mtr$flushCtx(top);
			s1mtr$recycle(ctxPool.get(), top);
			s1mtr$updateActive();
		}
	}

	/**
	 * GraphicsHolder.translate 入口探测：未走 StoredMatrixTransformations 的延迟渲染
	 * （PIDS 等直接在 GraphicsHolder 上平移到方块锚点）在这里建立临时归属上下文。
	 */
	public static void s1mtr$probeTranslate(GraphicsHolder holder, int matrixPushes, double tx, double ty, double tz) {
		if (!inDeferredPass || inStoredTransform || s1mtr$ACTIVE) {
			return;
		}
		if (!s1mtr$captureEnabled() || s1mtr$isShadowPass()) {
			return;
		}
		final DepthCullingService depth = DepthCullingService.get();
		if (!depth.s1mtr$isFrameReady()) {
			return;
		}
		// 平移量是相机相对量：加上主相机位置即平移后的世界位置
		final double wx = depth.s1mtr$camX() + tx;
		final double wy = depth.s1mtr$camY() + ty;
		final double wz = depth.s1mtr$camZ() + tz;
		final long key = TextureWireframeService.s1mtr$resolveAnchorKeyTight(wx, wy, wz);
		if (key == TextureWireframeService.NO_TARGET) {
			return;
		}
		final double[] anchor = new double[3];
		if (!TextureWireframeService.s1mtr$getTargetAnchor(key, anchor)) {
			return;
		}
		s1mtr$syncFrame(depth.s1mtr$frameSerial());
		Ctx ctx = ctxPool.get().pollFirst();
		if (ctx == null) {
			ctx = new Ctx();
		}
		ctx.set(key, holder, matrixPushes, anchor[0], anchor[1], anchor[2], false);
		deferredStack.get().addLast(ctx);
		statProbe++;
		s1mtr$updateActive();
	}

	/** 顶点钩子入口（相机相对视空间坐标）；仅在 {@link #s1mtr$ACTIVE} 时由混入调用。 */
	public static void s1mtr$captureVertex(double vx, double vy, double vz) {
		statCapCalls++;
		Ctx ctx = deferredStack.get().peekLast();
		if (ctx == null) {
			ctx = immediate.get();
		}
		if (ctx == null) {
			return;
		}
		if (ctx.shadow) {
			statCapShadow++;
			return;
		}
		final DepthCullingService depth = DepthCullingService.get();
		if (!depth.s1mtr$viewToWorld(vx, vy, vz, vertexWorld)) {
			return;
		}
		statAccum++;
		s1mtr$accumulate(ctx, depth.s1mtr$frameSerial(), vertexWorld[0], vertexWorld[1], vertexWorld[2]);
	}

	private static void s1mtr$accumulate(Ctx ctx, int serial, double wx, double wy, double wz) {
		if (!Double.isFinite(wx) || !Double.isFinite(wy) || !Double.isFinite(wz)) {
			return;
		}
		if (!ctx.hasBox || ctx.serial != serial) {
			ctx.serial = serial;
			ctx.hasBox = true;
			ctx.minX = ctx.maxX = wx;
			ctx.minY = ctx.maxY = wy;
			ctx.minZ = ctx.maxZ = wz;
			return;
		}
		if (wx < ctx.minX) ctx.minX = wx;
		if (wx > ctx.maxX) ctx.maxX = wx;
		if (wy < ctx.minY) ctx.minY = wy;
		if (wy > ctx.maxY) ctx.maxY = wy;
		if (wz < ctx.minZ) ctx.minZ = wz;
		if (wz > ctx.maxZ) ctx.maxZ = wz;
	}

	/** 一个延迟 lambda（或即时渲染）结束时，把该 lambda 的顶点盒登记到方块本帧的分件列表。 */
	private static void s1mtr$flushCtx(Ctx ctx) {
		if (!ctx.hasBox) {
			return;
		}
		Entry e = entries.get(ctx.key);
		if (e == null) {
			e = new Entry();
			entries.put(ctx.key, e);
		}
		if (e.accumSerial != ctx.serial) {
			e.accumSerial = ctx.serial;
			e.frameBoxes.clear();
			e.ax = ctx.ax;
			e.ay = ctx.ay;
			e.az = ctx.az;
			dirty.add(ctx.key);
		}
		e.frameBoxes.add(new double[]{ctx.minX, ctx.minY, ctx.minZ, ctx.maxX, ctx.maxY, ctx.maxZ});
	}

	private static double s1mtr$volume(double[] b) {
		return (b[3] - b[0]) * (b[4] - b[1]) * (b[5] - b[2]);
	}

	private static double[] s1mtr$union(double[] a, double[] b) {
		if (a == null) {
			return b.clone();
		}
		a[0] = Math.min(a[0], b[0]);
		a[1] = Math.min(a[1], b[1]);
		a[2] = Math.min(a[2], b[2]);
		a[3] = Math.max(a[3], b[3]);
		a[4] = Math.max(a[4], b[4]);
		a[5] = Math.max(a[5], b[5]);
		return a;
	}

	/**
	 * 帧切换时提交上一帧累计的顶点包围盒（在读取判定盒之前调用，每帧只需一次有效提交）。
	 */
	public static void s1mtr$commitFrame(int serial) {
		if (serial == lastCommitSerial) {
			return;
		}
		lastCommitSerial = serial;
		s1mtr$syncFrame(serial);
		inStoredTransform = false;
		if (!dirty.isEmpty()) {
			for (Long k : dirty) {
				final Entry e = entries.get(k);
				if (e == null || e.frameBoxes.isEmpty()) {
					continue;
				}
				// 按延迟 lambda 分件：主几何（体量最大的分件）加上体量相近的主要分件与所有平面贴图分件；
				// 门灯、门端框等小配件分件不并入主盒——它们贴在门扇边缘/上方，会把盒撑高撑深，只有一侧有灯时
				// 会造成左右不对称，门扇滑动时与静止小配件取并集还会让盒“变尺寸”而不是跟着移动；
				// 它们各自作为独立判定盒保留，仍参与剔除（任一盒可见即不剔除）。
				double mainVol = 0;
				for (int i = 0; i < e.frameBoxes.size(); i++) {
					final double vol = s1mtr$volume(e.frameBoxes.get(i));
					if (vol > mainVol) {
						mainVol = vol;
					}
				}
				double[] merged = null;
				final java.util.ArrayList<double[]> accessories = new java.util.ArrayList<>();
				for (int i = 0; i < e.frameBoxes.size(); i++) {
					final double[] b = e.frameBoxes.get(i);
					final double vol = s1mtr$volume(b);
					if (vol <= 1.0e-6 || mainVol <= 1.0e-6 || vol >= mainVol * 0.6) {
						merged = s1mtr$union(merged, b);
					} else {
						accessories.add(b);
					}
				}
				final double[] mainSane = merged == null ? null
						: s1mtr$sanitizePadded(merged, e.ax, e.ay, e.az);
				if (mainSane == null) {
					statCommitReject++;
					e.frameBoxes.clear();
					continue;
				}
				final java.util.ArrayList<double[]> saneList = new java.util.ArrayList<>();
				saneList.add(mainSane);
				for (int i = 0; i < accessories.size(); i++) {
					final double[] accSane = s1mtr$sanitizePadded(accessories.get(i), e.ax, e.ay, e.az);
					if (accSane == null || s1mtr$contains(mainSane, accSane)) {
						continue;
					}
					boolean dup = false;
					for (int j = 1; j < saneList.size(); j++) {
						if (s1mtr$contains(saneList.get(j), accSane) || s1mtr$contains(accSane, saneList.get(j))) {
							dup = true;
							break;
						}
					}
					if (!dup) {
						saneList.add(accSane);
					}
				}
				// 每帧用本帧真实顶点范围整体替换：门扇滑动/转臂/指针等可动几何自动跟随当前姿态，
				// 不能与旧盒取并集（否则动画扫过的全部位置会累积成一大片，且单帧异常会永久污染）。
				final double[][] saneArr = saneList.toArray(new double[0][]);
				final boolean changed = e.boxes == null || s1mtr$boxesChanged(e.boxes, saneArr);
				if (changed && S1mtrConfig.debugMode() && statBoxLogs < 40) {
					statBoxLogs++;
					final int bx = (int) (k >> 38) << 6 >> 6;
					final int by = (int) (k >> 26 & 0xFFF) << 20 >> 20;
					final int bz = (int) (k & 0x3FFFFFF) << 6 >> 6;
					System.out.println("[s1box] " + bx + "," + by + "," + bz
							+ " size=(" + fmt(mainSane[3] - mainSane[0]) + "," + fmt(mainSane[4] - mainSane[1]) + "," + fmt(mainSane[5] - mainSane[2]) + ")"
							+ " box=(" + fmt(mainSane[0]) + ".." + fmt(mainSane[3]) + ", " + fmt(mainSane[1]) + ".." + fmt(mainSane[4]) + ", " + fmt(mainSane[2]) + ".." + fmt(mainSane[5]) + ")"
							+ " anchor=(" + fmt(e.ax) + "," + fmt(e.ay) + "," + fmt(e.az) + ")"
							+ " boxes=" + saneArr.length
							+ " renderer=" + TextureWireframeService.s1mtr$getTargetRendererName(k));
				}
				e.boxes = saneArr;
				e.lastFrame = serial;
				statCommitOk++;
				e.frameBoxes.clear();
			}
			dirty.clear();
		}
		s1mtr$prune(serial);
		statFrames++;
		if (S1mtrConfig.debugMode() && statFrames >= 180) {
			statFrames = 0;
			System.out.println("[s1cap] imm=" + statImm + " anchor=" + statAnchor + " anchorMiss=" + statAnchorMiss
					+ " probe=" + statProbe + " capCalls=" + statCapCalls + " shadowSkip=" + statCapShadow
					+ " accum=" + statAccum + " commitOk=" + statCommitOk + " commitReject=" + statCommitReject
					+ " hit=" + statHit + " miss=" + statMiss + " leak=" + statLeak + " entries=" + entries.size()
					+ " shadowNow=" + s1mtr$isShadowPass());
			statImm = statAnchor = statAnchorMiss = statProbe = statCapCalls = statCapShadow = 0;
			statAccum = statCommitOk = statCommitReject = statHit = statMiss = statLeak = 0;
			statBoxLogs = 0;
		}
	}

	private static double[] s1mtr$sanitizePadded(double[] box, double anchorX, double anchorY, double anchorZ) {
		final double[] raw = {
				box[0] - PAD, box[1] - PAD, box[2] - PAD,
				box[3] + PAD, box[4] + PAD, box[5] + PAD
		};
		return DecorationGeometryCache.s1mtr$sanitizeBox(raw, anchorX, anchorY, anchorZ);
	}

	/** inner 是否被 outer 包含（允许 1e-3 误差）。 */
	private static boolean s1mtr$contains(double[] outer, double[] inner) {
		return inner[0] >= outer[0] - 1.0e-3 && inner[1] >= outer[1] - 1.0e-3 && inner[2] >= outer[2] - 1.0e-3
				&& inner[3] <= outer[3] + 1.0e-3 && inner[4] <= outer[4] + 1.0e-3 && inner[5] <= outer[5] + 1.0e-3;
	}

	private static boolean s1mtr$boxesChanged(double[][] oldBoxes, double[][] newBoxes) {
		if (oldBoxes.length != newBoxes.length) {
			return true;
		}
		for (int b = 0; b < oldBoxes.length; b++) {
			for (int i = 0; i < 6; i++) {
				if (Math.abs(oldBoxes[b][i] - newBoxes[b][i]) > 0.05) {
					return true;
				}
			}
		}
		return false;
	}

	private static String fmt(double v) {
		return String.format(java.util.Locale.ROOT, "%.3f", v);
	}

	/**
	 * 取某装饰方块的自动捕获包围盒列表（boxes[0] 为主几何盒，其余为独立配件盒）；
	 * 尚未捕获/已过期/全部不合法返回 null（调用方 fail-open）。
	 * 查询本身视为“仍在参与判定”，顺延过期计时。
	 */
	public static double[][] s1mtr$getCapturedBoxes(long key, double anchorX, double anchorY, double anchorZ, int serial) {
		final Entry e = entries.get(key);
		if (e == null || e.boxes == null || e.boxes.length == 0) {
			statMiss++;
			return null;
		}
		if (serial - e.lastFrame > TTL_FRAMES) {
			entries.remove(key);
			dirty.remove(key);
			return null;
		}
		final java.util.ArrayList<double[]> saneList = new java.util.ArrayList<>(e.boxes.length);
		for (int i = 0; i < e.boxes.length; i++) {
			final double[] sane = DecorationGeometryCache.s1mtr$sanitizeBox(e.boxes[i], anchorX, anchorY, anchorZ);
			if (sane != null) {
				saneList.add(sane);
			}
		}
		if (saneList.isEmpty()) {
			entries.remove(key);
			dirty.remove(key);
			statMiss++;
			return null;
		}
		e.lastFrame = serial;
		statHit++;
		return saneList.toArray(new double[0][]);
	}

	private static void s1mtr$prune(int serial) {
		if (entries.size() < 128 || serial == lastPruneSerial) {
			return;
		}
		lastPruneSerial = serial;
		if (serial % 60 != 0) {
			return;
		}
		final Iterator<Map.Entry<Long, Entry>> it = entries.entrySet().iterator();
		while (it.hasNext()) {
			final Map.Entry<Long, Entry> en = it.next();
			final Entry e = en.getValue();
			if (!e.frameBoxes.isEmpty() && e.accumSerial == serial) {
				continue;
			}
			if (serial - e.lastFrame > TTL_FRAMES) {
				it.remove();
				dirty.remove(en.getKey());
			}
		}
	}
}
