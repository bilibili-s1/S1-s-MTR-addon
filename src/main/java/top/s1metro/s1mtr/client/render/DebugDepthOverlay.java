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
	}

	/**
	 * 列车 ID 缩短为 5 位：取 vehicleId 的高位异或低位再转 36 进制取前 5 位，
	 * 保留区分度的同时避免标签过长。与原长 ID 一一派生，便于对照。
	 */
	private static String shortVehicleId(long vehicleId) {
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
				? depth.s1mtr$boxOcclusion(screen) : boxOcclusionLocal(corners);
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
				? depth.s1mtr$boxOcclusion(screen) : boxOcclusionLocal(est);
		drawLabel(ctx, lines, client, depth, w, h, label, occlusion, box.culled, point, projected);

		if (matrix == null) {
			return;
		}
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

	/** 画调试标注；屏外时夹到边缘并加 [OUT] 前缀（不是方向箭头）。 */
	private static void drawLabel(DrawContext ctx, LineBatch lines, MinecraftClient client, DepthCullingService depth,
								  int w, int h, String label0, float occlusion, boolean culled,
								  double[] point, double[] projected) {
		String label = label0 + " occ=" + String.format("%.2f", occlusion);
		if (culled) {
			label = "§e" + label;
		}
		int lx, ly;
		if (offScreen(projected, w, h)) {
			final int[] edge = edgePosition(depth, w, h, point, projected);
			lx = edge[0]; ly = edge[1];
			label = "[OUT]" + label;
		} else {
			lx = (int) projected[0];
			ly = (int) projected[1];
		}
		final int lw = client.textRenderer.getWidth(label);
		lx = MathHelper.clamp(lx, 2, Math.max(2, w - lw - 4));
		ly = MathHelper.clamp(ly, 2, Math.max(2, h - 12));
		ctx.drawText(client.textRenderer, label, lx, ly, 0xFFFFFFFF, true);
		// drawText 内部会 tryDraw() 刷新 Immediate，旧 BufferBuilder 已结束：下次写入重新取缓冲
		lines.invalidate();
	}

	/** 屏内投影点或朝屏外物件的边缘位置（左上原点）。 */
	private static int[] edgePosition(DepthCullingService depth, int w, int h,
									  double[] point, double[] projected) {
		final int margin = 8;
		int x, y;
		if (projected == null) {
			// 相机后方：用世界方向在屏幕平面上的投影定位边缘
			final Vec3d eye = depth.s1mtr$getWireEye();
			final double[] dir = depth.s1mtr$screenDirection(
					point[0] - eye.x, point[1] - eye.y, point[2] - eye.z);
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
