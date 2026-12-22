package top.s1metro.s1mtr.client.render;

import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import top.s1metro.s1mtr.service.DepthCullingService;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * 调试叠加层：灰度显示低分深度缓冲，并在其上用 2D 屏幕坐标画剔除调试图形（永远置顶）。
 * <p>
 * 调试精度档位（{@link S1mtrConfig#debugPrecision()}）：
 * <ul>
 *   <li>0：世界空间模式——HUD 不画线框；线框改由 {@link DebugLineRenderer} 画在世界内、
 *       走 GPU 深度测试（被挡即不可见），统一绿色；仅在深度模式（同时开启灰度深度图）下
 *       MTR 物件全时剔除、只留线框骨架，灰度深度经原版核心着色器把世界方块直接着色；</li>
 *   <li>1：列车 + 装饰物/屏蔽门/动态文字贴图判定框（轨道隐藏）；</li>
 *   <li>2：加入轨道指示点，视野外被剔除的轨道/装饰物在屏幕边缘画黄色方块；</li>
 *   <li>3：轨道画完整线框（逐段透视 + 遮挡着色）；</li>
 *   <li>4：轨道以弯针（段中心线 + 箭头）显示，相邻段连成随弯道折转的针线。</li>
 * </ul>
 * 颜色统一：整件被剔除 → 全部黄色；未剔除 → 棱线逐段红（遮挡）/绿（露出），
 * 指示点三态：黄=剔除、红=部分遮挡、白=完全无遮挡。
 */
public final class DebugDepthOverlay {

	/** 剔除：整件黄色。 */
	private static final int COLOR_CULLED = 0xFFFFFF00;
	/** 未剔除但被遮住 = 红。 */
	private static final int COLOR_OCCLUDED = 0xFFFF3333;
	/** 未剔除且露出 = 绿。 */
	private static final int COLOR_VISIBLE = 0xFF33FF44;
	/** 指示点：完全无遮挡 = 白。 */
	private static final int COLOR_CLEAR = 0xFFFFFFFF;
	/** 轮廓模式最多绘制的真实模型部件盒：MTR 精细车型部件可达上百个，全画会拖慢 HUD。 */
	private static final int MAX_SILHOUETTE_BOXES = 40;
	/** 常规线框逐棱遮挡采样上限：按屏幕像素长度切段，32 段足以呈现红/绿过渡，避免逐点一次深度查询的高开销。 */
	private static final int STEP_CAP = 32;
	/** 反转渲染轮廓用粗采样：只求挡住/露出的分界，部件数量多时控制每帧查询次数。 */
	private static final int COARSE_STEP_CAP = 12;
	/** 轨道完整线框（3 档）段数多，进一步收窄采样。 */
	private static final int RAIL_STEP_CAP = 16;

	/** 渲染线程复用：线段近平面裁剪输出与屏幕投影、视口裁剪区间，避免逐棱逐点分配对象。 */
	private static final double[][] NEAR_CLIP = new double[2][3];
	private static final double[] PROJ_A = new double[3];
	private static final double[] PROJ_B = new double[3];
	private static final double[] CLIP_RANGE = new double[2];
	/** 轮廓模式复用：8 角投影矩阵变换与屏幕坐标。 */
	private static final Vector4f SIL_P = new Vector4f();
	private static final double[][] SIL_SCREEN = new double[8][2];

	/** 标签行高（原版字体 9px + 1px 间隔）。 */
	private static final int LABEL_ROW_H = 10;
	/** 屏内标签避让偏移（按列优先尝试，先上下再左右小步错开）。 */
	private static final int[][] LABEL_OFFSETS = {
			{0, 0}, {0, -LABEL_ROW_H}, {0, LABEL_ROW_H}, {0, -2 * LABEL_ROW_H}, {0, 2 * LABEL_ROW_H},
			{0, -3 * LABEL_ROW_H}, {0, 3 * LABEL_ROW_H}, {0, -4 * LABEL_ROW_H}, {0, 4 * LABEL_ROW_H}
	};
	/** 近距离完整标签距离阈值（格）：超过该距离的屏内标签压缩为 more+XXX，靠近后才展开完整信息。 */
	private static final double NEAR_LABEL_DIST = 16.0;
	private static final double NEAR_LABEL_DIST_SQ = NEAR_LABEL_DIST * NEAR_LABEL_DIST;
	/** 屏内远景压缩网格：3x3，每格最多一个 more+XXX 汇总标签。 */
	private static final int FAR_GRID = 3;
	/** 屏外方向汇总桶数：4 个角 + 4 条边中点，对应物体的大致方向。 */
	private static final int DIR_SECTORS = 8;

	/** 帧内收集的屏内近距标签，统一在几何绘制结束后排布（避让 + 去重）。 */
	private static final java.util.ArrayList<LabelEntry> LABELS = new java.util.ArrayList<>();
	/** 帧内复用：标签占位矩形（位置绘制时清空）。 */
	private static final java.util.ArrayList<PlacedLabel> PLACED_LABELS = new java.util.ArrayList<>();
	/** 帧内累计：屏外各方向桶数量（4 角 + 4 边中点）。 */
	private static final int[] OFF_SCREEN_COUNTS = new int[DIR_SECTORS];
	/** 帧内累计：屏内远景各区域数量与投影坐标之和（用于 more+XXX 的落点）。 */
	private static final int[] FAR_COUNTS = new int[FAR_GRID * FAR_GRID];
	private static final double[] FAR_SUM_X = new double[FAR_GRID * FAR_GRID];
	private static final double[] FAR_SUM_Y = new double[FAR_GRID * FAR_GRID];

	private DebugDepthOverlay() {
	}

	public static void register() {
		HudRenderCallback.EVENT.register(DebugDepthOverlay::render);
	}

	private static void render(DrawContext drawContext, float tickDelta) {
		// 调试模式总闸门：未开启时所有调试覆盖层一律无效。
		if (!S1mtrConfig.debugMode()) {
			return;
		}
		// 0 档：线框在世界渲染阶段按真实深度测试绘制（DebugLineRenderer），灰度深度由方块着色器输出；
		// HUD 这里整层跳过，也就省掉了逐段逐点的 CPU 遮挡采样（缓解持续追踪导致的掉帧）。
		if (S1mtrConfig.debugPrecision() <= 0) {
			return;
		}
		final boolean showGray = S1mtrConfig.debugDepthOverlayEnabled();
		final boolean geometry = S1mtrConfig.debugGeometryEnabled();
		if (!showGray && !geometry) {
			return;
		}
		final MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null) {
			return;
		}
		final DepthCullingService depth = DepthCullingService.get();
		final int w = drawContext.getScaledWindowWidth();
		final int h = drawContext.getScaledWindowHeight();

		// ===== 统一的 HUD 合成层：灰度底图 → 判定轮廓/线框 → 标签 =====
		// 1) 灰度底图：优先 GPU 采样深度纹理铺屏（零 CPU 开销、与判定同帧同口径）；
		//    GPU 着色器不可用才回退旧的 CPU 纹理。
		if (showGray) {
			if (!DepthGrayHudService.s1mtr$draw(w, h)) {
				// GPU 路径失败且深度纹理其实可用（着色器/驱动问题）时启用 CPU 灰度兜底，
				// 让回读路径下一帧开始生成灰度纹理；深度本身没就绪时不必切 CPU。
				if (depth.s1mtr$getDepthTextureId() > 0) {
					depth.s1mtr$enableCpuGrayFallback();
				}
				final Identifier texture = depth.s1mtr$getDebugDepthTextureId();
				if (texture != null) {
					// drawTexture(id,x,y,u,v,width,height,texWidth,texHeight) 的 UV 分母是 texWidth/texHeight。
					// 要整张纹理铺满屏幕，这里必须传绘制尺寸 w/h（UV 跨度正好 0..1），
					// 若传真实纹理尺寸 320x180，UV 会到 2.6 被 CLAMP，屏幕被割成 4 块重复拉伸。
					drawContext.drawTexture(texture, 0, 0, 0.0f, 0.0f, w, h, w, h);
				}
			}
		}

		if (!geometry) {
			return;
		}
		LABELS.clear();
		java.util.Arrays.fill(OFF_SCREEN_COUNTS, 0);
		java.util.Arrays.fill(FAR_COUNTS, 0);
		java.util.Arrays.fill(FAR_SUM_X, 0.0);
		java.util.Arrays.fill(FAR_SUM_Y, 0.0);
		final int precision = S1mtrConfig.debugPrecision();
		final boolean invert = S1mtrConfig.debugInvertRender();
		final boolean silhouette = S1mtrConfig.debugSilhouetteMode();
		// 2D 线框批处理：所有线段写入同一 GUI 顶点缓冲，由原版在 HUD 收尾统一提交一次
		final LineBatch lines = new LineBatch(drawContext);
		// 车厢：轮廓模式用真实判定几何；反转渲染只保留被遮红色段；否则常规分段线框
		for (TrainCullingService.CarBox box : TrainCullingService.get().s1mtr$getLiveCarBoxes()) {
			final String label = "V" + shortVehicleId(box.vehicleId) + "/C" + box.carNumber;
			if (silhouette && box.modelBoxes != null && box.modelToWorld != null) {
				drawSilhouetteBox(drawContext, lines, depth, client, w, h, box, label, invert);
			} else {
				final double[][] corners = DepthCullingService.s1mtr$getCarBoxCorners(
						box.cx, box.cy, box.cz, box.length, box.width, box.head, box.tail);
				drawTrackedBox(drawContext, lines, depth, client, w, h, precision, corners,
						label, box.culled, false, true, invert);
			}
		}
		// 装饰物/屏蔽门/动态文字贴图：全部档位都显示判定框；轨道只在 2 档起加入。
		// 反转渲染下这些非列车物件只保留标签文字，不画点/线框/边缘方块。
		for (TrainCullingService.DebugBox box : TrainCullingService.get().s1mtr$getDebugBoxes()) {
			if (box.rail && precision < 2) {
				continue; // 轨道按档位控制，1 档隐藏
			}
			drawTrackedBox(drawContext, lines, depth, client, w, h, precision, box.corners,
					box.label, box.culled, box.rail, false, invert);
		}
		// 所有标签在几何之后统一排布：屏外按 8 个方向汇总、屏内远景 more+XXX 压缩、近距完整标签避让/去重
		flushLabels(drawContext, client, w, h);
		lines.invalidate();
	}

	/**
	 * 列车 ID 缩短为 5 位：取 vehicleId 的高位异或低位再转 36 进制取前 5 位，
	 * 保留区分度的同时避免标签过长。与原长 ID 一一派生，便于对照。
	 */
	public static String shortVehicleId(long vehicleId) {
		long mixed = vehicleId ^ (vehicleId >>> 32);
		mixed = mixed * 0x9E3779B97F4A7C15L;
		mixed = mixed ^ (mixed >>> 28);
		String s = java.lang.Long.toString(Math.floorMod(mixed, 60466176L), 36); // 36^5 = 60,466,176
		while (s.length() < 5) {
			s = "0" + s;
		}
		return s.substring(0, 5).toLowerCase(java.util.Locale.ROOT);
	}

	/**
	 * 投影一个盒并按档位绘制：轨道走点/弯针/完整线框，其他物件始终画线框。
	 * 屏幕外且被剔除的轨道/装饰物在 2 档额外画黄色方向方块；车厢不画（文字已同位置）。
	 */
	private static void drawTrackedBox(DrawContext ctx, LineBatch lines, DepthCullingService depth, MinecraftClient client,
									   int w, int h, int precision, double[][] corners, String label0,
									   boolean culled, boolean rail, boolean car, boolean invert) {
		final double[] point = averagePoint(corners);
		final double[] projected = depth.s1mtr$projectPointToScreen(point[0], point[1], point[2]);
		final double[][] screen = depth.s1mtr$projectBoxToScreen(corners);
		final Vec3d targetEye = depth.s1mtr$getTargetEye();
		// show 模式：投影来自目标玩家视点，本地深度缓冲口径不同，遮挡改走射线判定
		final float occlusion = targetEye != null
				? boxOcclusionFromEye(client, targetEye, corners)
				: depth.s1mtr$hasDepth() && screen != null
				? depth.s1mtr$boxOcclusionWorld(corners) : boxOcclusionLocal(corners);
		final int pointColor = culled ? COLOR_CULLED
				: (occlusion > 0.02f ? COLOR_OCCLUDED : COLOR_CLEAR);
		final boolean off = offScreen(projected, w, h);
		// 空的 label 表示补充平面外框（贴在主物件盒上）：只画线框，不重复写文字/画指示器
		final boolean annotate = !label0.isEmpty();

		// 反转渲染：正常线框/指示点/边缘方块全部关闭；所有几何（车厢/轨道/装饰方块）
		// 只穿透画被地形遮挡处的红色轮廓，标签保留。轮廓模式由 drawSilhouetteBox 单独优化绘制。
		if (invert) {
			if (screen != null) {
				drawBoxEdges2D(ctx, lines, depth, client, targetEye, corners, culled, true, COARSE_STEP_CAP);
			}
			if (annotate) {
				drawLabel(ctx, lines, client, depth, w, h, label0, occlusion, culled, point, projected);
			}
			return;
		}

		if (screen == null) {
			// 全部角点都在相机后方：线框无法投影，但文字/指示器必须保留，
			// 否则背过身后就完全看不到这节车厢了。
			if (annotate && !car && precision == 2 && culled) {
				drawCullIndicator(lines, depth, w, h, point, projected);
			}
			if (annotate && !(rail && precision <= 2)) {
				drawLabel(ctx, lines, client, depth, w, h, label0, occlusion, culled, point, projected);
			}
			return;
		}

		if (rail && precision <= 2) {
			// 1/2 档：轨道每段只画一个指示点，三态着色
			if (projected != null) {
				drawPoint(lines, (float) projected[0], (float) projected[1], pointColor);
			}
		} else if (rail && precision == 4) {
			// 4 档：弯针——段中心线 + 前端箭头，相邻段首尾相接随弯道折转
			drawNeedle(ctx, lines, depth, client, targetEye, corners, culled);
		} else {
			// 3 档轨道 / 所有档位的车厢与装饰：完整线框
			drawBoxEdges2D(ctx, lines, depth, client, targetEye, corners, culled, false,
					rail ? RAIL_STEP_CAP : STEP_CAP);
		}

		// 2 档：超视角剔除指示器——被剔除且投影落在屏幕外时，在边缘标出黄色方块
		if (annotate && !car && precision == 2 && culled && off) {
			drawCullIndicator(lines, depth, w, h, point, projected);
		}

		if (!annotate || (rail && precision <= 2)) {
			return; // 补充平面 / 点模式标注：不画文字
		}
		drawLabel(ctx, lines, client, depth, w, h, label0, occlusion, culled, point, projected);
	}

	/**
	 * 轮廓模式：列车按判定实际使用的真实模型部件 AABB 的屏幕投影显示，而非估算 8 角盒。
	 * <p>
	 * 性能：不再走 {@code drawWorldSegment} 的逐棱逐像素遮挡采样（大模型 40 部件 × 12 棱 ×
	 * 24 步 = 每车厢上万次判定，是主要卡顿源）。改为每个部件 8 角只投影一次，
	 * 中心点做一次遮挡判定，然后直接画屏幕空间的 12 条棱：每部件 8 次投影 + 1 次判定。
	 * 反转渲染叠加时只画被挡住的部件轮廓；标签始终保留。
	 */
	private static void drawSilhouetteBox(DrawContext ctx, LineBatch lines, DepthCullingService depth, MinecraftClient client,
										  int w, int h, TrainCullingService.CarBox box,
										  String label, boolean invert) {
		final Vec3d targetEye = depth.s1mtr$getTargetEye();
		final Matrix4f matrix = box.modelToWorld;

		// 标签 oc 用估算盒算一次即可，避免逐部件重复统计
		final double[][] est = DepthCullingService.s1mtr$getCarBoxCorners(
				box.cx, box.cy, box.cz, box.length, box.width, box.head, box.tail);
		final double[] point = averagePoint(est);
		final double[] projected = depth.s1mtr$projectPointToScreen(point[0], point[1], point[2]);
		final double[][] screen = depth.s1mtr$projectBoxToScreen(est);
		final float occlusion = targetEye != null
				? boxOcclusionFromEye(client, targetEye, est)
				: depth.s1mtr$hasDepth() && screen != null
				? depth.s1mtr$boxOcclusionWorld(est) : boxOcclusionLocal(est);
		drawLabel(ctx, lines, client, depth, w, h, label, occlusion, box.culled, point, projected);

		if (matrix == null) {
			return;
		}
		s1mtr$diagnoseSilhouette(label, box, matrix, point);
		// 复用投影缓冲（HUD 单线程串行），避免每车厢每帧分配 8 角投影数组
		final Vector4f p = SIL_P;
		final double[][] sc = SIL_SCREEN;
		int drawn = 0;
		for (double[] b : box.modelBoxes) {
			if (drawn >= MAX_SILHOUETTE_BOXES) {
				break;
			}
			if (b == null || b.length < 6) {
				continue;
			}
			// 8 角变换到世界并投影到屏幕；任一角在相机后方则跳过该部件（贴脸时轮廓无意义）
			double cx = 0.0, cy = 0.0, cz = 0.0;
			boolean ok = true;
			for (int i = 0; i < 8; i++) {
				p.set((float) ((i & 1) == 0 ? b[0] : b[3]),
						(float) ((i & 2) == 0 ? b[1] : b[4]),
						(float) ((i & 4) == 0 ? b[2] : b[5]), 1.0f);
				matrix.transform(p);
				cx += p.x; cy += p.y; cz += p.z;
				if (!depth.s1mtr$projectPointToScreen(p.x, p.y, p.z, PROJ_A)) {
					ok = false;
					break;
				}
				sc[i][0] = PROJ_A[0];
				sc[i][1] = PROJ_A[1];
			}
			if (!ok) {
				continue;
			}
			// 过滤屏幕上过小（远到看不清）或过大（贴脸发散）的部件，省掉无意义的连线
			double minX = sc[0][0], maxX = sc[0][0], minY = sc[0][1], maxY = sc[0][1];
			for (int i = 1; i < 8; i++) {
				minX = Math.min(minX, sc[i][0]); maxX = Math.max(maxX, sc[i][0]);
				minY = Math.min(minY, sc[i][1]); maxY = Math.max(maxY, sc[i][1]);
			}
			if (maxX - minX < 1.5 && maxY - minY < 1.5) {
				continue;
			}
			if (Math.max(maxX - minX, maxY - minY) > 400.0) {
				continue;
			}

			// 每部件仅一次遮挡判定（高速模式为深度缓冲查询，show 模式为射线）
			final boolean partOccluded = box.culled
					|| pointOccluded(depth, client, targetEye, cx / 8.0, cy / 8.0, cz / 8.0);
			if (invert && !partOccluded) {
				continue; // 反转渲染：只画被挡住的部件
			}
			final int color = box.culled ? COLOR_CULLED : (partOccluded ? COLOR_OCCLUDED : COLOR_VISIBLE);
			for (int i = 0; i < 8; i++) {
				for (int bit = 0; bit < 3; bit++) {
					final int j = i ^ (1 << bit);
					if (j > i) {
						lines.line((float) sc[i][0], (float) sc[i][1],
								(float) sc[j][0], (float) sc[j][1], color);
					}
				}
			}
			drawn++;
		}
	}

	/**
	 * 登记调试标注（不立即绘制）：统一在 {@link #flushLabels} 中排布。
	 * <ul>
	 *   <li>屏幕外：不逐条显示，按物体大致方向累计到 4 角 + 4 边中点共 8 个方位桶，
	 *       最终以 {@code there has N items here} 汇总；</li>
	 *   <li>屏幕内但距离超过 {@link #NEAR_LABEL_DIST}：压缩进 3x3 屏幕区域，以 {@code more+N} 汇总，
	 *       靠近到阈值内才展开完整标签。</li>
	 * </ul>
	 */
	private static void drawLabel(DrawContext ctx, LineBatch lines, MinecraftClient client, DepthCullingService depth,
								  int w, int h, String label0, float occlusion, boolean culled,
								  double[] point, double[] projected) {
		final boolean merge = S1mtrConfig.debugAutoMergeLabels();
		final boolean off = offScreen(projected, w, h);
		if (merge && off) {
			// 屏幕外：压缩成方向汇总，不再逐条堆叠 [OUT] 标签
			OFF_SCREEN_COUNTS[directionSector(depth, w, h, point, projected)]++;
			return;
		}
		if (merge) {
			final double ex = point[0] - depth.s1mtr$wireEyeX();
			final double ey = point[1] - depth.s1mtr$wireEyeY();
			final double ez = point[2] - depth.s1mtr$wireEyeZ();
			if (ex * ex + ey * ey + ez * ez > NEAR_LABEL_DIST_SQ) {
				// 远景：压缩进 3x3 屏幕区域，之后以 more+XXX 汇总
				final int col = MathHelper.clamp((int) (projected[0] * FAR_GRID / Math.max(1, w)), 0, FAR_GRID - 1);
				final int row = MathHelper.clamp((int) (projected[1] * FAR_GRID / Math.max(1, h)), 0, FAR_GRID - 1);
				final int idx = row * FAR_GRID + col;
				FAR_COUNTS[idx]++;
				FAR_SUM_X[idx] += projected[0];
				FAR_SUM_Y[idx] += projected[1];
				return;
			}
		}
		String label = label0 + " occ=" + String.format("%.2f", occlusion);
		if (culled || off) {
			// 屏外物件必然已被剔除，逐条显示时也标黄
			label = "§e" + label;
		}
		int lx, ly;
		if (projected != null) {
			lx = (int) projected[0];
			ly = (int) projected[1];
		} else {
			// 物体在相机后方：无投影点，按方向取屏幕边缘作为落点（后续 placeInside 会夹到屏内）
			final int[] edge = edgeAnchor(directionSector(depth, w, h, point, null), w, h);
			lx = edge[0];
			ly = edge[1];
		}
		final LabelEntry e = new LabelEntry();
		e.lx = lx;
		e.ly = ly;
		e.text = label;
		e.lw = client.textRenderer.getWidth(label);
		LABELS.add(e);
	}

	/** 8 方向扇区对应的屏幕边缘锚点（x, y）。 */
	private static int[] edgeAnchor(int sector, int w, int h) {
		return switch (sector) {
			case 0 -> new int[]{w, h / 2};
			case 1 -> new int[]{w, h};
			case 2 -> new int[]{w / 2, h};
			case 3 -> new int[]{0, h};
			case 4 -> new int[]{0, h / 2};
			case 5 -> new int[]{0, 0};
			case 6 -> new int[]{w / 2, 0};
			default -> new int[]{w, 0};
		};
	}

	/**
	 * 屏外物体的大致方向分桶（8 个扇区，每 45° 一个，分别对应 4 角与 4 边中点）：
	 * 0=右、1=右下、2=下、3=左下、4=左、5=左上、6=上、7=右上。
	 * 方向按屏幕宽高比归一，避免宽屏下左右扇区被压窄。
	 */
	private static int directionSector(DepthCullingService depth, int w, int h, double[] point, double[] projected) {
		final double dx, dy;
		if (projected != null) {
			dx = (projected[0] - w * 0.5) / Math.max(1.0, w * 0.5);
			dy = (projected[1] - h * 0.5) / Math.max(1.0, h * 0.5);
		} else {
			final double[] dir = depth.s1mtr$screenDirection(
					point[0] - depth.s1mtr$wireEyeX(),
					point[1] - depth.s1mtr$wireEyeY(),
					point[2] - depth.s1mtr$wireEyeZ());
			dx = dir[0];
			dy = dir[1];
		}
		if (dx == 0.0 && dy == 0.0) {
			return 0;
		}
		final int sector = (int) Math.floor((Math.atan2(dy, dx) + Math.PI / 8.0) / (Math.PI / 4.0));
		return ((sector % DIR_SECTORS) + DIR_SECTORS) % DIR_SECTORS;
	}

	/** 单条待绘标签（屏内近距完整标签 / 汇总标签）。 */
	private static final class LabelEntry {
		String text;
		int lw;
		/** 投影锚点坐标（左上原点）。 */
		int lx;
		int ly;
	}

	/** 已排定位置的标签（用于重叠检测）。 */
	private static final class PlacedLabel {
		final LabelEntry e;
		final int x;
		final int y;

		PlacedLabel(LabelEntry e, int x, int y) {
			this.e = e;
			this.x = x;
			this.y = y;
		}

		boolean hits(int px, int py, int pw, int ph) {
			return px < x + e.lw && px + pw > x && py < y + LABEL_ROW_H && py + ph > y;
		}
	}

	/**
	 * 统一排布并绘制本帧标签：
	 * <ul>
	 *   <li>屏外方向汇总：4 个角 + 4 条边中点各显示一条 {@code there has N items here}；</li>
	 *   <li>屏内近距标签：保持投影锚点，冲突时上下错开行；同一文本在重叠范围内去重；</li>
	 *   <li>屏内远景汇总：3x3 区域各显示 {@code more+N}（落点为该区域物体的投影平均位置）；</li>
	 *   <li>底边预留快捷栏 22px，标签不进入该区域。</li>
	 * </ul>
	 */
	private static void flushLabels(DrawContext ctx, MinecraftClient client, int w, int h) {
		final int margin = 4;
		// 快捷栏高度 22：底部安全线，任何标签都不越过
		final int safeBottom = Math.max(LABEL_ROW_H + margin, h - 22);
		PLACED_LABELS.clear();

		// 1) 屏外方向汇总（4 角 + 4 边中点）：固定贴边先占位，屏内标签再避让
		for (int sector = 0; sector < DIR_SECTORS; sector++) {
			final int count = OFF_SCREEN_COUNTS[sector];
			if (count <= 0) {
				continue;
			}
			// 屏外物件必然已被剔除，边缘汇总文字用黄色
			final String text = "§ethere has " + count + " items here";
			final int lw = client.textRenderer.getWidth(text);
			final int x, y;
			switch (sector) {
				case 0 -> { x = w - margin - lw; y = h / 2 - LABEL_ROW_H / 2; }   // 右边中点
				case 1 -> { x = w - margin - lw; y = safeBottom - LABEL_ROW_H; }  // 右下角
				case 2 -> { x = (w - lw) / 2; y = safeBottom - LABEL_ROW_H; }     // 下边中点
				case 3 -> { x = margin; y = safeBottom - LABEL_ROW_H; }           // 左下角
				case 4 -> { x = margin; y = h / 2 - LABEL_ROW_H / 2; }            // 左边中点
				case 5 -> { x = margin; y = margin; }                             // 左上角
				case 6 -> { x = (w - lw) / 2; y = margin; }                       // 上边中点
				default -> { x = w - margin - lw; y = margin; }                   // 右上角
			}
			final LabelEntry e = new LabelEntry();
			e.text = text;
			e.lw = lw;
			PLACED_LABELS.add(new PlacedLabel(e, x, y));
		}

		// 2) 屏内近距完整标签
		for (LabelEntry e : LABELS) {
			placeInside(e, w, safeBottom);
		}

		// 3) 屏内远景 more+XXX 汇总（落点为该区域物体的投影平均位置）
		for (int idx = 0; idx < FAR_COUNTS.length; idx++) {
			final int count = FAR_COUNTS[idx];
			if (count <= 0) {
				continue;
			}
			final LabelEntry e = new LabelEntry();
			e.text = "more+" + count;
			e.lw = client.textRenderer.getWidth(e.text);
			e.lx = (int) Math.round(FAR_SUM_X[idx] / count);
			e.ly = (int) Math.round(FAR_SUM_Y[idx] / count);
			placeInside(e, w, safeBottom);
		}

		for (PlacedLabel p : PLACED_LABELS) {
			ctx.drawText(client.textRenderer, p.e.text, p.x, p.y, 0xFFFFFFFF, true);
		}
	}

	/** 屏内标签：尽量贴原投影点，冲突时按 LABEL_OFFSETS 上下错开；同文本重叠则去重。 */
	private static void placeInside(LabelEntry e, int w, int safeBottom) {
		final int maxX = Math.max(2, w - e.lw - 2);
		final int maxY = Math.max(2, safeBottom - LABEL_ROW_H);
		final int baseX = MathHelper.clamp(e.lx, 2, maxX);
		final int baseY = MathHelper.clamp(e.ly, 2, maxY);
		for (int[] off : LABEL_OFFSETS) {
			final int x = baseX + off[0];
			final int y = baseY + off[1];
			if (x < 2 || y < 2 || x > maxX || y > maxY) {
				continue;
			}
			boolean hit = false;
			for (PlacedLabel p : PLACED_LABELS) {
				if (p.hits(x, y, e.lw, LABEL_ROW_H)) {
					if (p.e.text.equals(e.text)) {
						return; // 同一文本已在附近画出，去重
					}
					hit = true;
					break;
				}
			}
			if (!hit) {
				PLACED_LABELS.add(new PlacedLabel(e, x, y));
				return;
			}
		}
		PLACED_LABELS.add(new PlacedLabel(e, baseX, baseY));
	}

	/** 屏内投影点或朝屏外物件的边缘位置（左上原点）。 */
	private static int[] edgePosition(DepthCullingService depth, int w, int h,
									  double[] point, double[] projected) {
		final int margin = 8;
		int x, y;
		if (projected == null) {
			// 相机后方：用世界方向在屏幕平面上的投影定位边缘
			final double[] dir = depth.s1mtr$screenDirection(
					point[0] - depth.s1mtr$wireEyeX(),
					point[1] - depth.s1mtr$wireEyeY(),
					point[2] - depth.s1mtr$wireEyeZ());
			x = (int) (w * 0.5 + dir[0] * (Math.min(w, h) * 0.5 - margin));
			y = (int) (h * 0.5 + dir[1] * (Math.min(w, h) * 0.5 - margin));
		} else {
			x = (int) projected[0];
			y = (int) projected[1];
		}
		return new int[]{
				MathHelper.clamp(x, margin, Math.max(margin, w - margin)),
				MathHelper.clamp(y, margin, Math.max(margin, h - margin))
		};
	}

	/** 诊断：模型盒经矩阵变换后的世界范围 vs 估算盒中心（每个标签只打一次）。 */
	private static final java.util.Set<String> SIL_DIAG_DONE = new java.util.HashSet<>();
	private static void s1mtr$diagnoseSilhouette(String label, TrainCullingService.CarBox box,
													Matrix4f matrix, double[] anchorEstimate) {
		if (SIL_DIAG_DONE.contains(label)) {
			return;
		}
		SIL_DIAG_DONE.add(label);
		double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
		double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
		final Vector4f p = new Vector4f();
		for (double[] b : box.modelBoxes) {
			if (b == null || b.length < 6) {
				continue;
			}
			for (int i = 0; i < 8; i++) {
				p.set((float) ((i & 1) == 0 ? b[0] : b[3]),
						(float) ((i & 2) == 0 ? b[1] : b[4]),
						(float) ((i & 4) == 0 ? b[2] : b[5]), 1.0f);
				matrix.transform(p);
				minX = Math.min(minX, p.x); maxX = Math.max(maxX, p.x);
				minY = Math.min(minY, p.y); maxY = Math.max(maxY, p.y);
				minZ = Math.min(minZ, p.z); maxZ = Math.max(maxZ, p.z);
			}
		}
		top.s1metro.s1mtr.S1mtraddon.LOGGER.info(
				"[s1sil] {} anchorEst=({},{},{}) modelWorld=[{},{},{} .. {},{},{}] m={}",
				label, anchorEstimate[0], anchorEstimate[1], anchorEstimate[2],
				minX, minY, minZ, maxX, maxY, maxZ, matrix.toString());
	}

	/** 8 角平均作为轨道段/装饰物的指示点世界坐标。 */
	private static double[] averagePoint(double[][] corners) {
		double x = 0.0, y = 0.0, z = 0.0;
		for (double[] c : corners) {
			x += c[0]; y += c[1]; z += c[2];
		}
		return new double[]{x / corners.length, y / corners.length, z / corners.length};
	}

	private static boolean offScreen(double[] projected, int w, int h) {
		if (projected == null) {
			return true; // 相机后方无法投影
		}
		return projected[0] < 0 || projected[0] > w || projected[1] < 0 || projected[1] > h;
	}

	/**
	 * 8 角盒 12 条棱 / 4 角贴图平面 4 条边，逐段着色。
	 * occludedOnly=true 为反转渲染：只画被地形挡住的红色段，露出的段完全跳过。
	 */
	private static void drawBoxEdges2D(DrawContext ctx, LineBatch lines, DepthCullingService depth, MinecraftClient client,
									   Vec3d targetEye, double[][] corners, boolean culled,
									   boolean occludedOnly, int stepCap) {
		if (corners.length == 4) {
			for (int i = 0; i < 4; i++) {
				drawWorldSegment(ctx, lines, depth, client, targetEye,
						corners[i], corners[(i + 1) & 3], culled, occludedOnly, stepCap);
			}
			return;
		}
		for (int i = 0; i < 8; i++) {
			for (int bit = 0; bit < 3; bit++) {
				final int j = i ^ (1 << bit);
				if (j > i) {
					drawWorldSegment(ctx, lines, depth, client, targetEye,
							corners[i], corners[j], culled, occludedOnly, stepCap);
				}
			}
		}
	}

	/**
	 * 画一条世界线段：
	 * <ul>
	 *   <li>先按相机近平面裁剪线段（跨近平面的棱不再整条丢弃，避免贴脸时只剩远端端面框）；</li>
	 *   <li>投影后再按视口裁剪到屏幕内，避免在屏外数千像素上打点；</li>
	 *   <li>按屏幕像素长度切段，每段重新投影后做点级遮挡判定；</li>
	 *   <li>剔除时整条黄色并跳过逐点采样；</li>
	 *   <li>occludedOnly=true（反转渲染）时露出的段完全不画，只有被挡段画红色。</li>
	 * </ul>
	 */
	private static void drawWorldSegment(DrawContext ctx, LineBatch lines, DepthCullingService depth, MinecraftClient client,
										 Vec3d targetEye, double[] a, double[] b, boolean culled,
										 boolean occludedOnly, int stepCap) {
		if (!depth.s1mtr$clipSegmentNear(a, b, NEAR_CLIP)) {
			return;
		}
		final double ax = NEAR_CLIP[0][0], ay = NEAR_CLIP[0][1], az = NEAR_CLIP[0][2];
		final double bx = NEAR_CLIP[1][0], by = NEAR_CLIP[1][1], bz = NEAR_CLIP[1][2];
		if (!depth.s1mtr$projectPointToScreen(ax, ay, az, PROJ_A)
				|| !depth.s1mtr$projectPointToScreen(bx, by, bz, PROJ_B)) {
			return;
		}
		// 2D 视口裁剪（Liang–Barsky）：得到可见部分的屏幕参数区间 [t0, t1]
		final int sw = client.getWindow().getScaledWidth();
		final int sh = client.getWindow().getScaledHeight();
		if (!clipSegmentToViewport(PROJ_A[0], PROJ_A[1], PROJ_B[0], PROJ_B[1], 0.0, 0.0, sw, sh, CLIP_RANGE)) {
			return;
		}
		final double t0 = CLIP_RANGE[0], t1 = CLIP_RANGE[1];
		final double sx0 = PROJ_A[0] + (PROJ_B[0] - PROJ_A[0]) * t0;
		final double sy0 = PROJ_A[1] + (PROJ_B[1] - PROJ_A[1]) * t0;
		final double sx1 = PROJ_A[0] + (PROJ_B[0] - PROJ_A[0]) * t1;
		final double sy1 = PROJ_A[1] + (PROJ_B[1] - PROJ_A[1]) * t1;

		// 剔除件整条黄线一笔画完；其余按屏幕像素长度切段（上限按模式收紧），每段一次遮挡判定
		if (culled && !occludedOnly) {
			lines.line((float) sx0, (float) sy0, (float) sx1, (float) sy1, COLOR_CULLED);
			return;
		}
		final int steps = MathHelper.clamp(
				(int) Math.ceil(Math.max(Math.abs(sx1 - sx0), Math.abs(sy1 - sy0))), 1, stepCap);
		float prevX = Float.NaN, prevY = Float.NaN;
		boolean prevOccluded = false;
		for (int s = 0; s <= steps; s++) {
			final double f = t0 + (t1 - t0) * s / steps;
			final double wx = ax + (bx - ax) * f;
			final double wy = ay + (by - ay) * f;
			final double wz = az + (bz - az) * f;
			final boolean occluded = pointOccluded(depth, client, targetEye, wx, wy, wz);
			final float nx = (float) (sx0 + (sx1 - sx0) * s / steps);
			final float ny = (float) (sy0 + (sy1 - sy0) * s / steps);
			if (!Float.isNaN(prevX)) {
				if (occludedOnly) {
					if (prevOccluded) {
						lines.line(prevX, prevY, nx, ny, COLOR_OCCLUDED);
					}
				} else {
					lines.line(prevX, prevY, nx, ny,
							prevOccluded ? COLOR_OCCLUDED : COLOR_VISIBLE);
				}
			}
			prevX = nx;
			prevY = ny;
			prevOccluded = occluded;
		}
	}

	/** Liang–Barsky 线段裁剪到屏幕矩形；返回可见参数区间写入 out[0..1]（0..1），完全在屏外返回 false。 */
	private static boolean clipSegmentToViewport(double x1, double y1, double x2, double y2,
												 double minX, double minY, double maxX, double maxY,
												 double[] out) {
		double t0 = 0.0, t1 = 1.0;
		final double dx = x2 - x1, dy = y2 - y1;
		for (int i = 0; i < 4; i++) {
			final double p = i == 0 ? -dx : i == 1 ? dx : i == 2 ? -dy : dy;
			final double q = i == 0 ? x1 - minX : i == 1 ? maxX - x1 : i == 2 ? y1 - minY : maxY - y1;
			if (Math.abs(p) < 1.0e-12) {
				if (q < 0.0) {
					return false;
				}
			} else {
				final double r = q / p;
				if (p < 0.0) {
					if (r > t1) {
						return false;
					}
					if (r > t0) {
						t0 = r;
					}
				} else {
					if (r < t0) {
						return false;
					}
					if (r < t1) {
						t1 = r;
					}
				}
			}
		}
		out[0] = t0;
		out[1] = t1;
		return true;
	}

	/** 4 档弯针：后端中心 → 前端中心的中心线 + 前端箭头。 */
	private static void drawNeedle(DrawContext ctx, LineBatch lines, DepthCullingService depth, MinecraftClient client,
								   Vec3d targetEye, double[][] corners, boolean culled) {
		// RailCullMixin 写入的角点顺序：0-3 后端两侧上下，4-7 前端两侧上下
		final double[] rear = new double[3], front = new double[3];
		for (int i = 0; i < 8; i++) {
			final double[] target = i < 4 ? rear : front;
			target[0] += corners[i][0] * 0.25;
			target[1] += corners[i][1] * 0.25;
			target[2] += corners[i][2] * 0.25;
		}
		drawWorldSegment(ctx, lines, depth, client, targetEye, rear, front, culled, false, STEP_CAP);

		final double[] a = depth.s1mtr$projectPointToScreen(rear[0], rear[1], rear[2]);
		final double[] b = depth.s1mtr$projectPointToScreen(front[0], front[1], front[2]);
		if (a == null || b == null) {
			return;
		}
		final int color = culled ? COLOR_CULLED
				: (pointOccluded(depth, client, targetEye, front[0], front[1], front[2]) ? COLOR_OCCLUDED : COLOR_VISIBLE);
		final double dx = b[0] - a[0], dy = b[1] - a[1];
		final double len = Math.hypot(dx, dy);
		if (len < 1.0) {
			return;
		}
		final double ux = dx / len, uy = dy / len;
		final double px = -uy, py = ux;
		final double backX = b[0] - ux * 6.0, backY = b[1] - uy * 6.0;
		lines.line((float) b[0], (float) b[1], (float) (backX + px * 3.5), (float) (backY + py * 3.5), color);
		lines.line((float) b[0], (float) b[1], (float) (backX - px * 3.5), (float) (backY - py * 3.5), color);
	}

	/** 2 档超视角指示器：轨道/装饰物在屏幕外被剔除时，在边缘朝其方向画黄色方块。 */
	private static void drawCullIndicator(LineBatch lines, DepthCullingService depth,
										  int w, int h, double[] point, double[] projected) {
		final int[] edge = edgePosition(depth, w, h, point, projected);
		lines.rect(edge[0] - 4, edge[1] - 4, edge[0] + 4, edge[1] + 4, COLOR_CULLED);
	}

	/** 画一个 9x9 指示点（中心对齐）。 */
	private static void drawPoint(LineBatch lines, float x, float y, int color) {
		lines.rect(x - 2.0f, y - 2.0f, x + 3.0f, y + 3.0f, color);
	}

	/** 单点遮挡：show 模式走射线，本地模式走深度缓冲（原始坐标重载，避免逐点打包数组）。 */
	private static boolean pointOccluded(DepthCullingService depth, MinecraftClient client,
										 Vec3d targetEye, double x, double y, double z) {
		if (targetEye != null) {
			return TrainCullingService.s1mtr$isOccludedFromEye(client, targetEye, x, y, z);
		}
		if (depth.s1mtr$hasDepth()) {
			return depth.s1mtr$pointOccludedWorld(x, y, z);
		}
		// 射线模式下深度缓冲不可用，回落 DDA 射线，保证红/绿分段与点三态仍然有效
		return TrainCullingService.s1mtr$isPointOccludedLocal(x, y, z);
	}

	/** 单点遮挡（数组坐标重载，保留给少量非热路径调用）。 */
	private static boolean pointOccluded(DepthCullingService depth, MinecraftClient client,
										 Vec3d targetEye, double[] p) {
		return pointOccluded(depth, client, targetEye, p[0], p[1], p[2]);
	}

	/** 射线模式下的盒遮挡度：8 角各自向本地相机发射线，统计被挡比例。 */
	private static float boxOcclusionLocal(double[][] corners) {
		int blocked = 0;
		for (double[] c : corners) {
			if (TrainCullingService.s1mtr$isPointOccludedLocal(c[0], c[1], c[2])) {
				blocked++;
			}
		}
		return corners.length == 0 ? 0.0f : (float) blocked / corners.length;
	}

	/** 盒整体遮挡度（0=完全露出，1=完全遮住），show 模式走射线。 */
	private static float boxOcclusionFromEye(MinecraftClient client, Vec3d eye, double[][] corners) {
		int blocked = 0;
		for (double[] c : corners) {
			if (TrainCullingService.s1mtr$isOccludedFromEye(client, eye, c[0], c[1], c[2])) {
				blocked++;
			}
		}
		return corners.length == 0 ? 0.0f : (float) blocked / corners.length;
	}

	/**
	 * 2D 线框批处理：把每条线段折算成 1px 细四边形、每个点/指示方块折算成矩形，统一写入 GUI 顶点缓冲。
	 * 旧的逐像素 {@code ctx.fill} 每个像素都会触发一次 tryDraw（整批 Immediate 刷新 + 深度开关），
	 * 是调试线框的主要 CPU 开销。
	 * <p>
	 * {@code DrawContext.drawText} 内部会调用 tryDraw 刷新并结束当前 BufferBuilder，
	 * 因此文字绘制后需 {@link #invalidate()}，下次写入时重新获取缓冲。
	 */
	private static final class LineBatch {
		private final DrawContext ctx;
		private final Matrix4f matrix;
		private VertexConsumer consumer;

		LineBatch(DrawContext ctx) {
			this.ctx = ctx;
			this.matrix = new Matrix4f(ctx.getMatrices().peek().getPositionMatrix());
		}

		void invalidate() {
			this.consumer = null;
		}

		private VertexConsumer vc() {
			VertexConsumer c = this.consumer;
			if (c == null) {
				c = ctx.getVertexConsumers().getBuffer(RenderLayer.getGui());
				this.consumer = c;
			}
			return c;
		}

		/** 画 1px 细线（屏幕坐标，左上原点），color 为 ARGB。 */
		void line(float x1, float y1, float x2, float y2, int color) {
			final float dx = x2 - x1;
			final float dy = y2 - y1;
			final float len = (float) Math.sqrt(dx * dx + dy * dy);
			if (len < 1.0e-4f) {
				return;
			}
			final float half = 0.55f;
			final float hx = -dy / len * half;
			final float hy = dx / len * half;
			final float a = ((color >>> 24) & 0xFF) / 255.0f;
			final float r = ((color >> 16) & 0xFF) / 255.0f;
			final float g = ((color >> 8) & 0xFF) / 255.0f;
			final float b = (color & 0xFF) / 255.0f;
			final VertexConsumer vc = vc();
			// 顶点顺序与 DrawContext.fill 一致（左上→左下→右下→右上）
			vertex(vc, x1 - hx, y1 - hy, r, g, b, a);
			vertex(vc, x1 + hx, y1 + hy, r, g, b, a);
			vertex(vc, x2 + hx, y2 + hy, r, g, b, a);
			vertex(vc, x2 - hx, y2 - hy, r, g, b, a);
		}

		/** 填充矩形（屏幕坐标，左上原点）。 */
		void rect(float x1, float y1, float x2, float y2, int color) {
			final float a = ((color >>> 24) & 0xFF) / 255.0f;
			final float r = ((color >> 16) & 0xFF) / 255.0f;
			final float g = ((color >> 8) & 0xFF) / 255.0f;
			final float b = (color & 0xFF) / 255.0f;
			final VertexConsumer vc = vc();
			vertex(vc, x1, y1, r, g, b, a);
			vertex(vc, x1, y2, r, g, b, a);
			vertex(vc, x2, y2, r, g, b, a);
			vertex(vc, x2, y1, r, g, b, a);
		}

		private void vertex(VertexConsumer vc, float x, float y, float r, float g, float b, float a) {
			vc.vertex(matrix, x, y, 0.0f).color(r, g, b, a).next();
		}
	}
}
