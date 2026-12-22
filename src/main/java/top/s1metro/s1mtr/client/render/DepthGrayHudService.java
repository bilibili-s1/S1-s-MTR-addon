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
	/** 诊断：只打印一次无深度/绘制成功信息，避免每帧刷屏。 */
	private static boolean loggedNoDepth;
	private static boolean loggedFirstDraw;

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
		} catch (Throwable e) {
			failed = true;
			// 仅当 GPU 路径彻底不可用时才启用 CPU 逐像素灰度（有掉帧代价）
			DepthCullingService.get().s1mtr$enableCpuGrayFallback();
			S1mtraddon.LOGGER.warn("s1mtr HUD 灰度深度着色器加载失败，回退 CPU 灰度图: {}", e.toString());
		}
		return program;
	}

	/** 本帧是否可用 GPU 灰度铺屏（纹理就绪 + 着色器就绪）。 */
	public static boolean s1mtr$available() {
		final DepthCullingService depth = DepthCullingService.get();
		return !failed && depth.s1mtr$getDepthTextureId() > 0 && program() != null;
	}

	/**
	 * 铺屏绘制灰度深度。调用方需保证 HUD 阶段的正交投影矩阵已就位（DrawContext 默认矩阵栈）。
	 *
	 * @return true 表示已绘制，false 表示失败（调用方回退 CPU 纹理）
	 */
	public static boolean s1mtr$draw(int width, int height) {
		final DepthCullingService depth = DepthCullingService.get();
		if (width <= 0 || height <= 0) {
			return false;
		}
		// GPU 灰度只需要 GPU 侧深度纹理，不依赖 CPU 回读缓冲（没有列车判定时回读不会发生，
		// 旧实现用 hasDepth() 会把「没有列车」误判成「深度不可用」而完全不显示灰度图）。
		final int depthTexId = depth.s1mtr$getDepthTextureId();
		if (depthTexId <= 0) {
			if (!loggedNoDepth) {
				loggedNoDepth = true;
				S1mtraddon.LOGGER.warn(
						"s1mtr HUD 灰度深度图不可用：深度缓冲未就绪（需开启高性能剔除；Iris 光影包生效时不支持）status={}",
						depth.s1mtr$getStatus());
			}
			return false;
		}
		final ShaderProgram shader = program();
		if (shader == null) {
			return false;
		}
		final Matrix4f prevProj = RenderSystem.getProjectionMatrix();
		// 诊断：记录进入 HUD 回调时的环境矩阵（必须拷贝，getModelViewMatrix() 返回的是会被 applyModelViewMatrix 改写的共享对象）。
		final Matrix4f ambientMv = new Matrix4f(RenderSystem.getModelViewMatrix());
		final net.minecraft.client.util.math.MatrixStack viewStack = RenderSystem.getModelViewStack();
		boolean viewPushed = false;
		try {
			active = true;
			// 不依赖 HUD 阶段的 ModelView（原版是 T(0,0,-11000)，不同版本/其他模组可能改动）：
			// 自己压入单位矩阵并把投影改成以视空间 z=0 为中心的正交矩阵，顶点 z=0 必然落在裁剪体内。
			final Matrix4f proj = new Matrix4f().setOrtho(0.0f, width, height, 0.0f, -1000.0f, 1000.0f);
			RenderSystem.setProjectionMatrix(proj, com.mojang.blaze3d.systems.VertexSorter.BY_DISTANCE);
			viewStack.push();
			viewPushed = true;
			viewStack.loadIdentity();
			RenderSystem.applyModelViewMatrix();

			RenderSystem.disableDepthTest();
			// 关闭面剔除：HUD 结束时面剔除状态取决于最后一个 GUI 图层，若仍是 GL_CULL_FACE，
			// 整片四边形会因背面朝被静默剔除（无日志、无报错，表现为「灰度图完全没出现」）。
			RenderSystem.disableCull();
			// 同理清掉可能残留的裁剪矩形，避免整片四边形被裁在屏幕外。
			RenderSystem.disableScissor();
			RenderSystem.setShader(() -> shader);
			RenderSystem.setShaderTexture(0, depthTexId);
			// 本帧投影矩阵参数：与 CPU 判定/线性化完全同一组值
			final float m22 = depth.s1mtr$projM22();
			final float m32 = depth.s1mtr$projM32();
			final net.minecraft.client.gl.GlUniform params = shader.getUniform("S1mtrDepthParams");
			if (params != null) {
				params.set(m22, m32);
			}
			shader.markUniformsDirty();

			final BufferBuilder buffer = Tessellator.getInstance().getBuffer();
			buffer.begin(VertexFormat.DrawMode.QUADS, VertexFormats.POSITION_TEXTURE);
			// 深度纹理原点在左下，drawContext 屏幕原点在左上：v 翻转（顶边 v=1，底边 v=0）
			buffer.vertex(0.0, 0.0, 0.0).texture(0.0f, 1.0f).next();
			buffer.vertex(width, 0.0, 0.0).texture(1.0f, 1.0f).next();
			buffer.vertex(width, height, 0.0).texture(1.0f, 0.0f).next();
			buffer.vertex(0.0, height, 0.0).texture(0.0f, 0.0f).next();
			Tessellator.getInstance().draw();

			if (!loggedFirstDraw) {
				loggedFirstDraw = true;
				S1mtraddon.LOGGER.info("[s1gray] HUD 灰度已绘制 tex={} size={}x{} m22={} m32={} ambientMvZ={} prevProjZ=[{},{}]",
						depthTexId, width, height, m22, m32, ambientMv.m32(),
						prevProj.m22(), prevProj.m32());
			}
			return true;
		} catch (Throwable t) {
			// 一次性失败（例如驱动不支持/实例化异常）后停用 GPU 路径，改由 CPU 灰度图兜底，
			// 否则调用方会一路拿到 true 却始终什么也不显示。
			failed = true;
			depth.s1mtr$enableCpuGrayFallback();
			S1mtraddon.LOGGER.warn("s1mtr HUD 灰度铺屏失败，回退 CPU 灰度图: {}", t.toString());
			return false;
		} finally {
			active = false;
			if (viewPushed) {
				viewStack.pop();
				RenderSystem.applyModelViewMatrix();
			}
			RenderSystem.setProjectionMatrix(prevProj, com.mojang.blaze3d.systems.VertexSorter.BY_DISTANCE);
		}
	}

	/** 配置关闭后释放着色器资源。 */
	public static void s1mtr$reset() {
		failed = false;
		loggedNoDepth = false;
		loggedFirstDraw = false;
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
