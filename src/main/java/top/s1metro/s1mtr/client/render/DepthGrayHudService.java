package top.s1metro.s1mtr.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.ShaderProgram;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.Tessellator;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormats;
import org.joml.Matrix4f;
import top.s1metro.s1mtr.S1mtraddon;
import top.s1metro.s1mtr.service.DepthCullingService;

/**
 * 1–4 档灰度深度底图：GPU 直接采样低分深度纹理铺屏。
 * <p>
 * 旧实现在 CPU 侧逐像素 {@code NativeImage.setColor}（320×180 ≈ 5.7 万次 JNI 调用）
 * 再上传纹理，每帧阻塞渲染线程造成掉帧，且灰度帧与判定框帧错位。
 * 这里改为把 blit 后的深度纹理（GPU 端已就绪）交给片元着色器线性化输出灰度，
 * CPU 零逐像素开销，且灰度与判定读的是同一帧同一份深度。
 * <p>
 * 着色器资源 {@code s1mtr_depth_hud.*} 随模组 jar 作为资源包加载，失败时回退旧 CPU 纹理。
 */
public final class DepthGrayHudService {

	private static final String SHADER_NAME = "s1mtr_depth_hud";

	private static ShaderProgram program;
	private static boolean failed;
	private static boolean active;

	private DepthGrayHudService() {
	}

	private static ShaderProgram program() {
		if (failed) {
			return null;
		}
		if (program != null) {
			return program;
		}
		final MinecraftClient client = MinecraftClient.getInstance();
		if (client == null) {
			return null;
		}
		try {
			program = new ShaderProgram(client.getResourceManager(), SHADER_NAME, VertexFormats.POSITION_TEXTURE);
		} catch (Exception e) {
			failed = true;
			// 仅当 GPU 路径彻底不可用时才启用 CPU 逐像素灰度（有掉帧代价）
			DepthCullingService.get().s1mtr$enableCpuGrayFallback();
			S1mtraddon.LOGGER.warn("s1mtr HUD 灰度深度着色器加载失败，回退 CPU 灰度图: {}", e.getMessage());
		}
		return program;
	}

	/** 本帧是否可用 GPU 灰度铺屏（纹理就绪 + 着色器就绪）。 */
	public static boolean s1mtr$available() {
		final DepthCullingService depth = DepthCullingService.get();
		return !failed && depth.s1mtr$hasDepth() && depth.s1mtr$getDepthTextureId() > 0 && program() != null;
	}

	/**
	 * 铺屏绘制灰度深度。调用方需保证 HUD 阶段的正交投影矩阵已就位（DrawContext 默认矩阵栈）。
	 *
	 * @return true 表示已绘制，false 表示失败（调用方回退 CPU 纹理）
	 */
	public static boolean s1mtr$draw(int width, int height) {
		final ShaderProgram shader = program();
		final DepthCullingService depth = DepthCullingService.get();
		if (shader == null || width <= 0 || height <= 0) {
			return false;
		}
		try {
			active = true;
			// HUD 阶段替换投影矩阵为屏幕像素正交矩阵（左0右width、上0下height），
			// 必须在 setShader 之前设置，ShaderProgram 绑定时才会上传 ProjMat。
			final Matrix4f proj = new Matrix4f().setOrtho(0.0f, width, height, 0.0f, -1000.0f, 1000.0f);
			final Matrix4f prevProj = RenderSystem.getProjectionMatrix();
			RenderSystem.setProjectionMatrix(proj, com.mojang.blaze3d.systems.VertexSorter.BY_DISTANCE);

			RenderSystem.disableDepthTest();
			RenderSystem.setShader(() -> shader);
			RenderSystem.setShaderTexture(0, depth.s1mtr$getDepthTextureId());
			// 本帧投影矩阵参数：与 CPU 判定/线性化完全同一组值
			final float m22 = depth.s1mtr$projM22();
			final float m32 = depth.s1mtr$projM32();
			shader.getUniform("S1mtrDepthParams").set(m22, m32);
			shader.markUniformsDirty();

			final BufferBuilder buffer = Tessellator.getInstance().getBuffer();
			buffer.begin(VertexFormat.DrawMode.QUADS, VertexFormats.POSITION_TEXTURE);
			// 深度纹理原点在左下，drawContext 屏幕原点在左上：v 翻转（顶边 v=1，底边 v=0）
			buffer.vertex(0.0, 0.0, 0.0).texture(0.0f, 1.0f).next();
			buffer.vertex(width, 0.0, 0.0).texture(1.0f, 1.0f).next();
			buffer.vertex(width, height, 0.0).texture(1.0f, 0.0f).next();
			buffer.vertex(0.0, height, 0.0).texture(0.0f, 0.0f).next();
			Tessellator.getInstance().draw();

			RenderSystem.setProjectionMatrix(prevProj, com.mojang.blaze3d.systems.VertexSorter.BY_DISTANCE);
			return true;
		} catch (Throwable t) {
			S1mtraddon.LOGGER.warn("s1mtr HUD 灰度铺屏失败，回退 CPU 灰度图: {}", t.getMessage());
			return false;
		} finally {
			active = false;
		}
	}

	/** 配置关闭后释放着色器资源。 */
	public static void s1mtr$reset() {
		if (program != null) {
			try {
				program.close();
			} catch (Exception ignored) {
			}
			program = null;
		}
	}

	public static boolean s1mtr$isActive() {
		return active;
	}
}
