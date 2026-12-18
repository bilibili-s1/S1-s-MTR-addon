package top.s1metro.s1mtr.client.render;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.ShaderProgram;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.resource.ResourceFactory;
import top.s1metro.s1mtr.S1mtraddon;
import top.s1metro.s1mtr.service.S1mtrConfig;

import java.util.Set;

/**
 * 0 档 + 灰度深度：用原版核心着色器机制把世界方块直接着色成灰度深度。
 * <p>
 * 原版 {@link ShaderProgram} 会从资源包 {@code assets/minecraft/shaders/core/<name>.json}
 * 读取着色器（本模组 jar 作为资源包提供 {@code s1mtr_depth_gray} 一组文件），
 * 因此不需要自建 GL 管线：运行时按当前地形着色器的 {@link VertexFormat} 加载这份
 * 资源包着色器，并在 {@code RenderSystem.setShader} 时替换当前正在使用的原版地形程序
 * （solid / cutout / cutout_mipped / translucent 等），只在 0 档且开启灰度深度时生效。
 */
public final class DepthGrayShaderService {

	/** 需要被替换为灰度深度的原版地形着色器程序名。 */
	private static final Set<String> TERRAIN_PROGRAMS = Set.of(
			"rendertype_solid",
			"rendertype_cutout",
			"rendertype_cutout_mipped",
			"rendertype_translucent",
			"rendertype_translucent_moving_block",
			"rendertype_translucent_no_crumbling"
	);

	/** 资源包内核心着色器文件名（assets/minecraft/shaders/core/s1mtr_depth_gray.*）。 */
	private static final String SHADER_NAME = "s1mtr_depth_gray";

	private static ShaderProgram program;
	private static VertexFormat cachedFormat;
	private static ResourceFactory cachedFactory;
	private static boolean failed;

	private DepthGrayShaderService() {
	}

	/** 「0 档 + 灰度深度」是否开启，供混入点在每帧大量 setShader 调用中快速短路。 */
	public static boolean s1mtr$active() {
		return S1mtrConfig.debugDepthShaderMode();
	}

	/** 该原版程序是否应被替换为灰度深度着色器。 */
	public static boolean s1mtr$shouldReplace(ShaderProgram original) {
		if (original == null) {
			return false;
		}
		final String name = original.getName();
		return name != null && TERRAIN_PROGRAMS.contains(name);
	}

	/**
	 * 取得（必要时加载）与给定顶点格式匹配的灰度深度程序；加载失败时返回 null 并停用，
	 * 由调用方回退原版着色器（不会崩溃）。
	 */
	public static ShaderProgram s1mtr$get(VertexFormat format) {
		final MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || failed || format == null) {
			return null;
		}
		final ResourceFactory factory = client.getResourceManager();
		if (program != null && cachedFormat == format && cachedFactory == factory) {
			return program;
		}
		if (program != null) {
			try {
				program.close();
			} catch (Exception ignored) {
			}
			program = null;
		}
		try {
			// 原版 ShaderProgram 构造器即从资源包 shaders/core/<name>.json 加载（含 vsh/fsh 与包含文件）
			program = new ShaderProgram(factory, SHADER_NAME, format);
			cachedFormat = format;
			cachedFactory = factory;
		} catch (Exception e) {
			failed = true;
			S1mtraddon.LOGGER.warn("s1mtr 灰度深度着色器加载失败，0档灰度深度将不生效: {}", e.getMessage());
		}
		return program;
	}

	/** 配置关闭后释放着色器资源（下次开启重新加载）。 */
	public static void s1mtr$reset() {
		failed = false;
		cachedFormat = null;
		cachedFactory = null;
		if (program != null) {
			try {
				program.close();
			} catch (Exception ignored) {
			}
			program = null;
		}
	}
}
