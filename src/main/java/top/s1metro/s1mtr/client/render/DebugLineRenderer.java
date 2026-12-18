package top.s1metro.s1mtr.client.render;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import top.s1metro.s1mtr.service.DepthCullingService;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

import java.util.List;

public final class DebugLineRenderer {

	public static void render(WorldRenderContext context) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null) {
			return;
		}

		TrainCullingService service = TrainCullingService.get();
		VertexConsumerProvider consumers = context.consumers();
		MatrixStack matrixStack = context.matrixStack();
		if (consumers == null || matrixStack == null) {
			return;
		}

		Camera camera = context.camera();
		if (camera == null) {
			return;
		}

		// WorldRenderContext 的矩阵栈只带相机旋转，没有相机平移：
		// 直接传世界坐标会让线段跟着摄像头走。压入 -cameraPos 后才是世界坐标系。
		matrixStack.push();
		Vec3d camPos = camera.getPos();
		matrixStack.translate(-camPos.x, -camPos.y, -camPos.z);
		try {
			MatrixStack.Entry entry = matrixStack.peek();
			Matrix4f positionMatrix = entry.getPositionMatrix();
			Matrix3f normalMatrix = entry.getNormalMatrix();

			// 「遮挡线框」统一由 DebugDepthOverlay 在 HUD 阶段用 2D 绘制（永远置顶、不被地形遮挡），
			// 这里不再走 3D 无深度层，避免重复绘制且仍被墙挡住。

			// 0 档：线框画在世界空间（RenderLayer.getLines 走深度测试），被挡即不可见，颜色统一无需区分；
			// 不经过 HUD 逐段逐点采样，省掉持续追踪的 CPU 开销。
			if (S1mtrConfig.debugWorldMode()) {
				renderWorldWireframes(consumers, positionMatrix, normalMatrix, service);
			}

			if (!service.s1mtr$isFreezeActive()) {
				return;
			}
			// 配置精度变化时自动重建检查点，调试时无需重复执行 /s1ray freeze
			service.s1mtr$syncPrecision();

			VertexConsumer buffer = consumers.getBuffer(RenderLayer.getLines());
			List<TrainCullingService.FrozenRay> rays = service.s1mtr$getFrozenRays();
			if (S1mtrConfig.trainCullingHighPerf()) {
				// 深度模式：画与深度判定完全同口径的车厢包围盒 + 朝向箭头 + 发命令时的相机线框
				renderDepthMode(buffer, positionMatrix, normalMatrix, rays,
						service.s1mtr$getFrozenCamPos());
			} else {
				renderRayMode(buffer, positionMatrix, normalMatrix, rays);
			}
		} finally {
			matrixStack.pop();
		}
	}

	/**
	 * 0 档世界空间线框：把本帧登记的车厢 / 轨道段 / 装饰盒的真实渲染盒画成 3D 线段。
	 * 统一绿色、走 GPU 深度测试（被地形遮挡的部分自然不可见），不再做逐点遮挡判定。
	 */
	private static void renderWorldWireframes(VertexConsumerProvider consumers, Matrix4f positionMatrix,
											  Matrix3f normalMatrix, TrainCullingService service) {
		final VertexConsumer buffer = consumers.getBuffer(RenderLayer.getLines());
		for (TrainCullingService.CarBox box : service.s1mtr$getLiveCarBoxes()) {
			final double[][] corners = DepthCullingService.s1mtr$getCarBoxCorners(
					box.cx, box.cy, box.cz, box.length, box.width, box.head, box.tail);
			drawBoxEdges(buffer, positionMatrix, normalMatrix, corners, 0.2f, 1.0f, 0.3f, 1.0f);
		}
		for (TrainCullingService.DebugBox box : service.s1mtr$getDebugBoxes()) {
			drawBoxEdges(buffer, positionMatrix, normalMatrix, box.corners, 0.2f, 1.0f, 0.3f, 1.0f);
		}
	}

	/** 旧逻辑：画检查点射线 + 车头朝向线框球。 */
	private static void renderRayMode(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
									  List<TrainCullingService.FrozenRay> rays) {
		for (TrainCullingService.FrozenRay ray : rays) {
			for (double[] seg : ray.segments) {
				if (seg.length < 9) {
					continue;
				}
				drawLine(buffer, positionMatrix, normalMatrix,
						(float) seg[0], (float) seg[1], (float) seg[2],
						(float) seg[3], (float) seg[4], (float) seg[5],
						(float) seg[6], (float) seg[7], (float) seg[8], 1.0f);
			}

			// 车头朝向调试：车头前方画一个青色线框球，球心沿前向偏离端面。
			float radius = 1.0f;
			float ahead = 1.5f;
			float sx = (float) (ray.frontX + ray.frontDirX * ahead);
			float sy = (float) ray.frontY;
			float sz = (float) (ray.frontZ + ray.frontDirZ * ahead);
			drawWireSphere(buffer, positionMatrix, normalMatrix, sx, sy, sz, radius,
					0.2f, 0.9f, 1.0f, 1.0f);
		}
	}

	/**
	 * 深度模式：每节车厢画
	 * <ul>
	 *   <li>绿色包围盒（与深度判定共用同一组角点，12 条棱）；</li>
	 *   <li>黄色朝向箭头（从车厢中心指向车头端面）；</li>
	 *   <li>发送 /s1ray freeze 那一刻相机所在位置的品红线框立方体（冻结后移动视角即可看到）。</li>
	 * </ul>
	 */
	private static void renderDepthMode(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
										List<TrainCullingService.FrozenRay> rays, Vec3d frozenCam) {
		for (TrainCullingService.FrozenRay ray : rays) {
			double[][] corners = DepthCullingService.s1mtr$getCarBoxCorners(
					ray.getCx(), ray.getCy(), ray.getCz(),
					ray.getCarLength(), ray.getCarWidth(),
					ray.getHead(), ray.getTail());
			drawBoxEdges(buffer, positionMatrix, normalMatrix, corners,
					0.2f, 1.0f, 0.3f, 1.0f);

			// 朝向箭头：车厢中心 → 车头端面
			drawArrow(buffer, positionMatrix, normalMatrix,
					(float) ray.getCx(), (float) ray.getCy() + 0.5f, (float) ray.getCz(),
					(float) ray.frontX, (float) ray.frontY + 0.5f, (float) ray.frontZ,
					0.9f, 0.85f, 0.2f, 1.0f);
		}

		// 发命令时相机所在位置的线框
		if (frozenCam != null) {
			drawWireCube(buffer, positionMatrix, normalMatrix,
					(float) frozenCam.x, (float) frozenCam.y, (float) frozenCam.z, 0.35f,
					1.0f, 0.2f, 0.9f, 1.0f);
		}
	}

	/**
	 * 画包围盒线框：
	 * <ul>
	 *   <li>8 角盒：12 条棱（角点索引相差恰好一个 bit 的两点连成一条棱）；</li>
	 *   <li>4 角平面（动态文字/贴图实际渲染平面）：按顺序首尾相连 4 条边。</li>
	 * </ul>
	 */
	private static void drawBoxEdges(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
									 double[][] corners, float r, float g, float b, float a) {
		if (corners.length == 4) {
			for (int i = 0; i < 4; i++) {
				double[] p1 = corners[i];
				double[] p2 = corners[(i + 1) & 3];
				drawLine(buffer, positionMatrix, normalMatrix,
						(float) p1[0], (float) p1[1], (float) p1[2],
						(float) p2[0], (float) p2[1], (float) p2[2],
						r, g, b, a);
			}
			return;
		}
		for (int i = 0; i < 8; i++) {
			for (int bit = 0; bit < 3; bit++) {
				int j = i ^ (1 << bit);
				if (j > i) {
					drawLine(buffer, positionMatrix, normalMatrix,
							(float) corners[i][0], (float) corners[i][1], (float) corners[i][2],
							(float) corners[j][0], (float) corners[j][1], (float) corners[j][2],
							r, g, b, a);
				}
			}
		}
	}

	/** 水平面内的箭头：主线 + 两侧箭翼。 */
	private static void drawArrow(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
								  float x1, float y1, float z1,
								  float x2, float y2, float z2,
								  float r, float g, float b, float a) {
		drawLine(buffer, positionMatrix, normalMatrix, x1, y1, z1, x2, y2, z2, r, g, b, a);
		double dx = x2 - x1;
		double dz = z2 - z1;
		double len = Math.sqrt(dx * dx + dz * dz);
		if (len <= 1e-5) {
			return;
		}
		dx /= len;
		dz /= len;
		// 水平右向（垂直于箭头方向）
		float px = (float) -dz;
		float pz = (float) dx;
		float headLen = 0.7f;
		float halfSpread = 0.4f;
		float bx = x2 - (float) dx * headLen;
		float bz = z2 - (float) dz * headLen;
		drawLine(buffer, positionMatrix, normalMatrix,
				x2, y2, z2, bx + px * halfSpread, y2, bz + pz * halfSpread, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix,
				x2, y2, z2, bx - px * halfSpread, y2, bz - pz * halfSpread, r, g, b, a);
	}

	/** 线框立方体：12 条棱。 */
	private static void drawWireCube(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
									 float cx, float cy, float cz, float half,
									 float r, float g, float b, float a) {
		// 8 个顶点：bit0 = ±x, bit1 = ±y, bit2 = ±z
		float[][] v = new float[8][3];
		for (int i = 0; i < 8; i++) {
			v[i][0] = cx + ((i & 1) == 0 ? -half : half);
			v[i][1] = cy + ((i & 2) == 0 ? -half : half);
			v[i][2] = cz + ((i & 4) == 0 ? -half : half);
		}
		for (int i = 0; i < 8; i++) {
			for (int bit = 0; bit < 3; bit++) {
				int j = i ^ (1 << bit);
				if (j > i) {
					drawLine(buffer, positionMatrix, normalMatrix,
							v[i][0], v[i][1], v[i][2],
							v[j][0], v[j][1], v[j][2], r, g, b, a);
				}
			}
		}
	}

	/** 线框球：三个正交圆（XY / XZ / YZ），每个圆 SEG 段近似。 */
	private static void drawWireSphere(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
									   float cx, float cy, float cz, float radius,
									   float r, float g, float b, float a) {
		final int segments = 24;
		for (int i = 0; i < segments; i++) {
			double t1 = 2.0 * Math.PI * i / segments;
			double t2 = 2.0 * Math.PI * (i + 1) / segments;
			float c1 = (float) Math.cos(t1), s1 = (float) Math.sin(t1);
			float c2 = (float) Math.cos(t2), s2 = (float) Math.sin(t2);
			// XY 平面
			drawLine(buffer, positionMatrix, normalMatrix,
					cx + radius * c1, cy + radius * s1, cz,
					cx + radius * c2, cy + radius * s2, cz, r, g, b, a);
			// XZ 平面
			drawLine(buffer, positionMatrix, normalMatrix,
					cx + radius * c1, cy, cz + radius * s1,
					cx + radius * c2, cy, cz + radius * s2, r, g, b, a);
			// YZ 平面
			drawLine(buffer, positionMatrix, normalMatrix,
					cx, cy + radius * c1, cz + radius * s1,
					cx, cy + radius * c2, cz + radius * s2, r, g, b, a);
		}
	}

	/**
	 * 画一条线段。
	 * <p>
	 * 原版 {@code rendertype_lines.vsh} 把 {@code Position + Normal} 再投一次屏，
	 * 用两者屏幕方向求线宽偏移方向；因此 Normal 必须填<b>线段自身方向</b>，
	 * 不能填常量 (0,1,0)——否则水平棱的偏移方向与棱平行退化成零面积（只剩竖直头尾），
	 * 俯仰接近正上/正下时投影趋近 0 归一化出 NaN 整段消失。
	 * 这里按实际两端点方向归一化后传给两个顶点。
	 */
	private static void drawLine(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
								 float x1, float y1, float z1,
								 float x2, float y2, float z2,
								 float r, float g, float b, float a) {
		float dx = x2 - x1;
		float dy = y2 - y1;
		float dz = z2 - z1;
		final float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (len > 1.0e-5f) {
			dx /= len;
			dy /= len;
			dz /= len;
		} else {
			dx = 0.0f;
			dy = 1.0f;
			dz = 0.0f;
		}
		buffer.vertex(positionMatrix, x1, y1, z1).color(r, g, b, a)
				.normal(normalMatrix, dx, dy, dz).next();
		buffer.vertex(positionMatrix, x2, y2, z2).color(r, g, b, a)
				.normal(normalMatrix, dx, dy, dz).next();
	}

	private DebugLineRenderer() {
	}
}
