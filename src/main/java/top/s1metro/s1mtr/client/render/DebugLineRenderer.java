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
					if (seg.length < 7) {
						continue;
					}
					int color = (int) seg[6];
					float r, g, b;
					switch (color) {
						case TrainCullingService.RAY_COLOR_BLOCKED:
							r = 1.0f; g = 0.0f; b = 0.0f;
							break;
						case TrainCullingService.RAY_COLOR_CLEAR:
						default:
							r = 1.0f; g = 1.0f; b = 1.0f;
							break;
					}
					drawLine(buffer, positionMatrix, normalMatrix,
							(float) seg[0], (float) seg[1], (float) seg[2],
							(float) seg[3], (float) seg[4], (float) seg[5],
							r, g, b, 1.0f);
				}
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

	private DebugLineRenderer() {
	}
}
