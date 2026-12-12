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
import top.s1metro.s1mtr.service.TrainCullingService;

import java.util.List;

public final class DebugLineRenderer {

	public static void render(WorldRenderContext context) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null) {
			return;
		}

		TrainCullingService service = TrainCullingService.get();
		if (!service.s1mtr$isFreezeActive()) {
			return;
		}

		// 配置精度变化时自动重建检查点，调试时无需重复执行 /s1ray freeze
		service.s1mtr$syncPrecision();

		VertexConsumerProvider consumers = context.consumers();
		MatrixStack matrixStack = context.matrixStack();
		if (consumers == null || matrixStack == null) {
			return;
		}

		Camera camera = context.camera();
		if (camera == null) {
			return;
		}

		VertexConsumer buffer = consumers.getBuffer(RenderLayer.getLines());

		// WorldRenderContext 的矩阵栈只带相机旋转，没有相机平移：
		// 直接传世界坐标会让线段跟着摄像头走。压入 -cameraPos 后才是世界坐标系。
		matrixStack.push();
		Vec3d camPos = camera.getPos();
		matrixStack.translate(-camPos.x, -camPos.y, -camPos.z);
		try {
			MatrixStack.Entry entry = matrixStack.peek();
			Matrix4f positionMatrix = entry.getPositionMatrix();
			Matrix3f normalMatrix = entry.getNormalMatrix();

			List<TrainCullingService.FrozenRay> rays = service.s1mtr$getFrozenRays();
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
		} finally {
			matrixStack.pop();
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

	private static void drawLine(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
								 float x1, float y1, float z1,
								 float x2, float y2, float z2,
								 float r, float g, float b, float a) {
		buffer.vertex(positionMatrix, x1, y1, z1).color(r, g, b, a).normal(normalMatrix, 0, 1, 0).next();
		buffer.vertex(positionMatrix, x2, y2, z2).color(r, g, b, a).normal(normalMatrix, 0, 1, 0).next();
	}

	private DebugLineRenderer() {
	}
}
