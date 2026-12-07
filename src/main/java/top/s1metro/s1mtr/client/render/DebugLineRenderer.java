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

			// 固定测试立方体线框：世界坐标 (0, 0, 0) 中心，半边长 2，亮绿色
			drawWireframeCube(buffer, positionMatrix, normalMatrix, 0, 0, 0, 2, 0.0f, 1.0f, 0.0f, 1.0f);

			// 固定测试线段：(0,0,0) -> (10,0,0)，亮红色，验证 freeze lines 绘制路径
			drawLine(buffer, positionMatrix, normalMatrix, 0, 0, 0, 10, 0, 0, 1.0f, 0.0f, 0.0f, 1.0f);

			List<double[]> lines = TrainCullingService.get().s1mtr$getFreezeLines();
			if (lines == null || lines.isEmpty()) {
				return;
			}

			for (double[] line : lines) {
				if (line.length < 7) {
					continue;
				}
				int color = (int) line[6];
				float r, g, b;
				switch (color) {
					case 1:
						r = 1.0f; g = 1.0f; b = 0.0f;
						break;
					case 2:
						r = 1.0f; g = 0.0f; b = 0.0f;
						break;
					case 0:
					default:
						r = 1.0f; g = 1.0f; b = 1.0f;
						break;
				}
				float a = 1.0f;

				drawLine(buffer, positionMatrix, normalMatrix,
						(float) line[0], (float) line[1], (float) line[2],
						(float) line[3], (float) line[4], (float) line[5],
						r, g, b, a);
			}
		} finally {
			matrixStack.pop();
		}
	}

	private static void drawLine(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
								 float x1, float y1, float z1,
								 float x2, float y2, float z2,
								 float r, float g, float b, float a) {
		buffer.vertex(positionMatrix, x1, y1, z1).color(r, g, b, a).normal(normalMatrix, 0, 1, 0).next();
		buffer.vertex(positionMatrix, x2, y2, z2).color(r, g, b, a).normal(normalMatrix, 0, 1, 0).next();
	}

	private static void drawWireframeCube(VertexConsumer buffer, Matrix4f positionMatrix, Matrix3f normalMatrix,
										  float cx, float cy, float cz, float half,
										  float r, float g, float b, float a) {
		float x1 = cx - half, x2 = cx + half;
		float y1 = cy - half, y2 = cy + half;
		float z1 = cz - half, z2 = cz + half;

		// 底面
		drawLine(buffer, positionMatrix, normalMatrix, x1, y1, z1, x2, y1, z1, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x2, y1, z1, x2, y1, z2, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x2, y1, z2, x1, y1, z2, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x1, y1, z2, x1, y1, z1, r, g, b, a);
		// 顶面
		drawLine(buffer, positionMatrix, normalMatrix, x1, y2, z1, x2, y2, z1, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x2, y2, z1, x2, y2, z2, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x2, y2, z2, x1, y2, z2, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x1, y2, z2, x1, y2, z1, r, g, b, a);
		// 竖边
		drawLine(buffer, positionMatrix, normalMatrix, x1, y1, z1, x1, y2, z1, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x2, y1, z1, x2, y2, z1, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x2, y1, z2, x2, y2, z2, r, g, b, a);
		drawLine(buffer, positionMatrix, normalMatrix, x1, y1, z2, x1, y2, z2, r, g, b, a);
	}

	private DebugLineRenderer() {
	}
}
