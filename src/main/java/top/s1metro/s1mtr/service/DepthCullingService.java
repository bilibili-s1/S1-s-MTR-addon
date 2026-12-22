package top.s1metro.s1mtr.service;

import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.SimpleFramebuffer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.mtr.core.tool.Vector;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.List;

/**
 * 高性能剔除（BETA）：复用当前帧主帧缓冲已渲染好的地形深度，替代逐点 DDA 射线。
 * <p>
 * 流程（方案 B，见 doc/EVAL_LOWRES_RENDERPIPE_CULLING.md）：
 * <ol>
 *   <li>{@code WorldRendererDepthBlitMixin} 在地形 pass 结束、实体 pass 开始时调用
 *       {@link #s1mtr$beginFrame}：{@code glBlitFramebuffer(GL_DEPTH_BUFFER_BIT)} 把主帧缓冲
 *       深度缩放到自建低分 {@link SimpleFramebuffer}（纯 GPU，不输出到屏幕）；</li>
 *   <li>列车渲染前 {@link #s1mtr$testCarVisible} 惰性触发一次性 {@code glReadPixels}
 *       整块回读（每帧最多一次同步），把低分深度图复制到 CPU 缓冲；</li>
 *   <li>车厢整体判定（无检查点）：车厢包围盒 8 个角投影成屏幕矩形，以车厢几何中心的
 *       投影深度为基准扫描矩形内的低分深度——任一像素是天空或深度 ≥ 中心深度 − 容差
 *       就判可见；全部像素都在车厢近面之前才剔除。视锥判定由投影 NDC 范围自然覆盖。</li>
 * </ol>
 * <p>
 * 保守策略（宁可漏剔，不误剔）：
 * <ul>
 *   <li>可见条件用车厢<b>几何中心</b>深度作基准：只要矩形内任一像素的地形深度不比它近，
 *       车厢表面就可能在该像素之前 → 判可见；剔除要求整个矩形全部被更近的地形盖住；</li>
 *   <li>天空（深度 = 1.0）判可见；</li>
 *   <li>深度容差随距离放大，角点跨越近平面、相机在方块内等情形直接判可见；</li>
 *   <li>超远距离与旧射线逻辑同口径直接判不可见。</li>
 * </ul>
 * <p>
 * 兼容性：装了 Sodium / Iris 时地形深度不写入主帧缓冲，本服务直接不可用
 * （{@link #s1mtr$testCarVisible} 返回 null），调用方回落旧 DDA 射线逻辑。
 */
public final class DepthCullingService {

	private static final DepthCullingService INSTANCE = new DepthCullingService();

	/** 精细度滑块 1-4 对应的低分深度分辨率（主分辨率百分比），数字越大越精确、回读开销越大。 */
	private static final int[] RESOLUTION_PCT = {50, 58, 67, 100};

	/** 深度比较容差基准项。 */
	private static final float DEPTH_EPS_BASE = 1.0e-5f;
	/** 深度比较容差随深度的相对项：窗口深度越接近 1（越远），精度越差，容差越大。 */
	private static final float DEPTH_EPS_REL = 1.5e-4f;

	/** 超过此距离（平方，格）的车厢直接视为不可见，与旧射线逻辑的 CULL_DIST_SQ 一致。 */
	private static final double MAX_DIST_SQ = 25000000.0;

	/** 低分深度目标；只在首帧或分辨率变化时重建/调整尺寸。 */
	private SimpleFramebuffer depthTarget;

	/** 本帧的投影矩阵与相机旋转视图矩阵、相机位置（beginFrame 捕获）。 */
	private final Matrix4f projectionMatrix = new Matrix4f();
	private final Matrix4f viewRotation = new Matrix4f();
	/** 相机视图旋转的逆矩阵（R_cam^-1 = RotY(-(yaw+180))·RotX(-pitch)），用于把视空间坐标还原为世界偏移。 */
	private final Matrix4f viewRotationInverse = new Matrix4f();
	/**
	 * 体积判定用的每像素视线基：对屏幕 NDC (nx, ny) 的像素，世界视线方向
	 * {@code dir = nx * A + ny * B + C}，且 t 参数正好等于沿相机前向的深度距离。
	 * beginFrame 根据投影矩阵的 m00/m11 与相机旋转逆矩阵预计算。
	 */
	private float rayAx, rayAy, rayAz, rayBx, rayBy, rayBz, rayCx, rayCy, rayCz;
	private double camX, camY, camZ;

	/**
	 * 调试线框专用的视点（{@code /s1ray show} 目标玩家）：与剔除用的 camX/Y/Z、viewRotation 分离。
	 * 剔除仍必须按本地相机口径（深度缓冲是本地相机渲染的）；只有 HUD 线框投影换成目标玩家视点。
	 * targetEye == null 表示未启用 show 或目标玩家不在加载区块，投影回退本地相机。
	 */
	private final Matrix4f wireViewRotation = new Matrix4f();
	private double wireCamX, wireCamY, wireCamZ;
	private Vec3d targetEye = null;

	/** 本帧投影/视图矩阵是否已捕获（与深度是否可用解耦，供线框投影使用）。 */
	private boolean frameReady = false;
	/** 本帧 blit 是否成功。 */
	private boolean depthReady = false;
	/** 本帧是否已完成深度回读。 */
	private boolean readbackDone = false;
	/** 诊断：blit / 回读失败只提示一次，便于定位「灰度深度图不显示」且不刷屏。 */
	private boolean depthBlitFailLogged = false;
	private boolean depthReadbackFailLogged = false;
	private boolean depthReadyLogged = false;

	/** 世界渲染帧序号：beginFrame 每帧自增，供贴图平面采样等按帧去重。 */
	private int frameSerial = 0;

	/** 渲染线程复用的投影/裁剪临时向量：HUD 逐棱逐点投影不再每次 new Vector4f，减少 GC 抖动。 */
	private final Vector4f scratchClip = new Vector4f();
	private final Vector4f scratchAux = new Vector4f();
	/** 顶点级几何捕获专用暂存（与线框采样分开，避免互相覆盖）。 */
	private final Vector4f scratchCapture = new Vector4f();

	/** 轨道段体积判定复用的 8 角数组（逐段串行调用，避免每段每帧分配 9 个数组）。 */
	private final double[][] scratchRailCorners = new double[8][3];

	/** CPU 侧深度缓冲（行主序，原点左下，与 glReadPixels / NDC 一致）。 */
	private FloatBuffer depthBuffer;
	/** 与 {@link #depthBuffer} 同一块直接内存的字节视图（glReadPixels 只收 ByteBuffer）。 */
	private ByteBuffer depthBytes;
	private int bufWidth = 0;
	private int bufHeight = 0;

	/* ===== 调试：原始深度灰度纹理 ===== */

	/** 灰度深度图的动态纹理；仅 debugDepthRaw 开启时创建。 */
	private NativeImageBackedTexture debugDepthTexture;
	/** 灰度图纹理 identifier（在纹理管理器注册后得到）。 */
	private Identifier debugDepthTextureId;
	/** 灰度图尺寸（与低分深度缓冲一致）。 */
	private int debugTexW = 0, debugTexH = 0;
	/** 标记灰度纹理需要上传（深度回读完成后置位，HUD 渲染时消费）。 */
	private boolean debugDepthDirty = false;
	/* ===== HUD 灰度深度图：可采样的判定深度纹理 ===== */

	/**
	 * 灰度 HUD 采样的深度纹理（自建，与判定同源）。
	 * <p>
	 * {@link SimpleFramebuffer} 的深度附件是 <b>renderbuffer</b>，不是纹理：把
	 * {@code getDepthAttachment()} 当纹理绑到采样器上时，OpenGL 的 texture / renderbuffer
	 * 名字空间相互独立，实际会绑到"同数值的某个真实纹理"（多半是主画面颜色），
	 * 表现为灰度图变成"给渲染好的画面套了层灰度滤镜"，与真正参与剔除的深度完全对不上。
	 * 因此每次 blit 深度时额外把同一份地形深度复制到这张自建深度纹理，HUD 只采它。
	 */
	private int grayDepthTex = 0;
	private int grayDepthFbo = 0;
	private int grayDepthW = 0;
	private int grayDepthH = 0;
	/** 本帧可采样深度纹理是否已就绪（未开启灰度图/未 blit 成功时为 false）。 */
	private boolean grayDepthReady = false;
	private boolean grayTargetFailLogged = false;

	/**
	 * 是否走 CPU 逐像素灰度回退。默认关闭——1–4 档改由 {@code DepthGrayHudService} 用 GPU
	 * 直接采样深度纹理铺屏，零 JNI 开销；只有着色器加载失败时才启用这条有掉帧代价的路径。
	 */
	private boolean cpuGrayFallback = false;

	private DepthCullingService() {
	}

	public static DepthCullingService get() {
		return INSTANCE;
	}

	/**
	 * 地形 pass 结束、实体 pass 开始时调用（每帧一次）：
	 * 把主帧缓冲深度 blit 到低分目标，并捕获本帧的投影/视图矩阵。
	 */
	public void s1mtr$beginFrame(Camera camera, Matrix4f projMatrix) {
		frameSerial++;
		depthReady = false;
		// 可采样深度纹理每帧先置无效：只有本帧 blit 成功，HUD 才允许采样（避免相机异常时用旧灰度配新判定框）
		grayDepthReady = false;
		readbackDone = false;
		targetEye = null;
		// 矩阵无条件捕获：线框投影只跟相机走，不能依赖深度 blit 是否成功，
		// 否则关掉高性能剔除（或 Sodium/Iris 不兼容）后线框会停在上一帧相机位置。
		frameReady = camera != null && projMatrix != null;
		if (frameReady) {
			projectionMatrix.set(projMatrix);
			// 原版世界视图旋转（1.20.1 / 1.20.4 renderWorld 字节码一致）：
			// multiply(POSITIVE_X.rotationDegrees(pitch)) → multiply(POSITIVE_Y.rotationDegrees(yaw + 180))
			// 即 M = RotX(pitch)·RotY(yaw+180)，变换方向 v' = RotX(RotY(v))。
			// 注意：它与 camera.getRotation() 及其共轭都相差 yaw 180°，
			// 用四元数会导致全部投影错位（背后车厢照常渲染、墙后永不剔除）。
			viewRotation.rotationX((float) Math.toRadians(camera.getPitch()));
			viewRotation.rotateY((float) Math.toRadians(camera.getYaw() + 180.0f));
			viewRotationInverse.set(viewRotation).invert();
			// 预计算每像素视线基：view 空间方向 = (ndc.x / m00, ndc.y / m11, -1)，再经 R_cam^-1 转到世界
			final float invM00 = projectionMatrix.m00() != 0.0f ? 1.0f / projectionMatrix.m00() : 1.0f;
			final float invM11 = projectionMatrix.m11() != 0.0f ? 1.0f / projectionMatrix.m11() : 1.0f;
			final Vector4f basis = new Vector4f();
			basis.set(invM00, 0.0f, 0.0f, 0.0f);
			viewRotationInverse.transform(basis);
			rayAx = basis.x; rayAy = basis.y; rayAz = basis.z;
			basis.set(0.0f, invM11, 0.0f, 0.0f);
			viewRotationInverse.transform(basis);
			rayBx = basis.x; rayBy = basis.y; rayBz = basis.z;
			basis.set(0.0f, 0.0f, -1.0f, 0.0f);
			viewRotationInverse.transform(basis);
			rayCx = basis.x; rayCy = basis.y; rayCz = basis.z;
			Vec3d camPos = camera.getPos();
			camX = camPos.x;
			camY = camPos.y;
			camZ = camPos.z;

			// 线框投影视点：show 激活且目标玩家在加载区块内时用其眼位/朝向，
			// 否则回退本地相机。剔除仍用上面的 camX/Y/Z + viewRotation，不受影响。
			final DebugViewpointService vp = DebugViewpointService.get();
			targetEye = vp.s1mtr$isActive() ? vp.s1mtr$eyePos(MinecraftClient.getInstance()) : null;
		// 灰度 HUD 底图每帧只能来自本帧深度：清掉上一帧的 dirty 标记，
		// 只有本帧回读成功生成纹理后才允许 HUD 绘制，避免掉帧时用旧灰度图配新判定框。
		debugDepthDirty = false;
		final float[] rot = targetEye == null ? null : vp.s1mtr$rotation(MinecraftClient.getInstance());
		if (targetEye != null && rot != null) {
				wireViewRotation.rotationX((float) Math.toRadians(rot[1]));
				wireViewRotation.rotateY((float) Math.toRadians(rot[0] + 180.0f));
				wireCamX = targetEye.x;
				wireCamY = targetEye.y;
				wireCamZ = targetEye.z;
			} else {
				wireViewRotation.set(viewRotation);
				wireCamX = camX;
				wireCamY = camY;
				wireCamZ = camZ;
			}
		}
		try {
			if (!S1mtrConfig.trainCullingEnabled() || !S1mtrConfig.trainCullingHighPerf()) {
				return;
			}
			if (s1mtr$incompatibleRenderer()) {
				return;
			}
			MinecraftClient client = MinecraftClient.getInstance();
			if (client == null || client.world == null || client.player == null) {
				return;
			}
			Framebuffer main = client.getFramebuffer();
			if (main == null || !main.useDepthAttachment
					|| main.textureWidth <= 0 || main.textureHeight <= 0) {
				return;
			}

			final int pct = RESOLUTION_PCT[MathHelper.clamp(S1mtrConfig.trainCullingPrecision(), 1, 4) - 1];
			final int tw = Math.max(1, main.textureWidth * pct / 100);
			final int th = Math.max(1, main.textureHeight * pct / 100);

			if (depthTarget == null) {
				depthTarget = new SimpleFramebuffer(tw, th, true, false);
			} else if (depthTarget.textureWidth != tw || depthTarget.textureHeight != th) {
				depthTarget.resize(tw, th, false);
			}

			final int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
			GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.fbo);
			GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, depthTarget.fbo);
			// 先把目标深度清成 1.0：万一驱动不支持深度 blit，读到的是"天空"→ 判可见（fail-open）
			GL11.glClearDepth(1.0D);
			GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
			GlStateManager._glBlitFrameBuffer(
					0, 0, main.textureWidth, main.textureHeight,
					0, 0, tw, th,
					GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);
			GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevFbo);
			GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevFbo);

			bufWidth = tw;
			bufHeight = th;
			depthReady = true;
			// 灰度 HUD 需要一份"可被采样器读取"的深度纹理：主画面深度再 blit 一份到自建纹理，
			// 保证 HUD 上看到的灰度就是判定用的同一份地形深度（同一帧、同一 blit 源）。
			if (S1mtrConfig.debugDepthOverlayEnabled()) {
				s1mtr$blitGrayDepth(main, tw, th, prevFbo);
			}
			if (S1mtrConfig.debugMode() && !depthReadyLogged) {
				depthReadyLogged = true;
				top.s1metro.s1mtr.S1mtraddon.LOGGER.info("[s1depth] 深度 blit 就绪 {}x{}（判定用 renderbuffer id={}，灰度采样纹理 id={}）", tw, th,
						depthTarget.getDepthAttachment(), grayDepthTex);
			}
		} catch (Throwable t) {
			depthReady = false;
			if (S1mtrConfig.debugMode() && !depthBlitFailLogged) {
				depthBlitFailLogged = true;
				top.s1metro.s1mtr.S1mtraddon.LOGGER.warn("[s1depth] 深度 blit 失败，灰度深度图/高性能剔除不可用: {}", t.toString());
			}
		}
	}

	/**
	 * 把主画面地形深度复制到自建可采样深度纹理，供 HUD 灰度图采样。
	 * <p>
	 * 与判定共用同一次深度源（地形 pass 结束时的主帧缓冲深度），所以灰度图上的遮挡轮廓
	 * 就是判定实际看到的东西：像素更亮 = 判定认为那里更远。
	 */
	private void s1mtr$blitGrayDepth(Framebuffer main, int tw, int th, int prevFbo) {
		try {
			if (!s1mtr$ensureGrayDepthTarget(tw, th)) {
				return;
			}
			GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.fbo);
			GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, grayDepthFbo);
			GL11.glClearDepth(1.0D);
			GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
			GlStateManager._glBlitFrameBuffer(
					0, 0, main.textureWidth, main.textureHeight,
					0, 0, tw, th,
					GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);
			grayDepthReady = true;
		} catch (Throwable t) {
			if (S1mtrConfig.debugMode() && !grayTargetFailLogged) {
				grayTargetFailLogged = true;
				top.s1metro.s1mtr.S1mtraddon.LOGGER.warn("[s1gray] 灰度深度纹理 blit 失败，灰度图不可用: {}", t.toString());
			}
		} finally {
			GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevFbo);
			GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevFbo);
		}
	}

	/** 建立/调整自建的可采样深度纹理与 FBO（尺寸随精度档位变化）。 */
	private boolean s1mtr$ensureGrayDepthTarget(int w, int h) {
		if (grayDepthTex != 0 && grayDepthFbo != 0 && w == grayDepthW && h == grayDepthH) {
			return true;
		}
		try {
			if (grayDepthTex == 0) {
				grayDepthTex = GL11.glGenTextures();
			}
			if (grayDepthFbo == 0) {
				grayDepthFbo = GL30.glGenFramebuffers();
			}
			final int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, grayDepthTex);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
			// 必须关闭阴影比较：开启比较模式时 texture() 返回 0/1 二值，灰度图会变成纯黑白剪影
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL14.GL_DEPTH_COMPONENT24, w, h, 0,
					GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, (ByteBuffer) null);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);

			final int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, grayDepthFbo);
			GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
					GL11.GL_TEXTURE_2D, grayDepthTex, 0);
			GL11.glDrawBuffer(GL11.GL_NONE);
			GL11.glReadBuffer(GL11.GL_NONE);
			final int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
			if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
				return false;
			}
			grayDepthW = w;
			grayDepthH = h;
			return true;
		} catch (Throwable t) {
			return false;
		}
	}

	/** 释放自建灰度深度目标（驱动不支持或尺寸反复异常时）。 */
	private void s1mtr$releaseGrayDepthTarget() {
		try {
			if (grayDepthFbo != 0) {
				GL30.glDeleteFramebuffers(grayDepthFbo);
			}
			if (grayDepthTex != 0) {
				GL11.glDeleteTextures(grayDepthTex);
			}
		} catch (Throwable ignored) {
		}
		grayDepthFbo = 0;
		grayDepthTex = 0;
		grayDepthW = 0;
		grayDepthH = 0;
		grayDepthReady = false;
	}

	/**
	 * 车厢可见性判定（高性能剔除路径，无检查点）。
	 *
	 * @return true = 可见；false = 屏幕矩形内全部像素被更近地形覆盖；null = 深度不可用，调用方应回落旧射线逻辑
	 */
	public Boolean s1mtr$testCarVisible(
			MinecraftClient client, Vec3d camPos,
			double cx, double cy, double cz,
			double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		return s1mtr$testCarVisible(client, camPos, cx, cy, cz, carLength, carWidth, headPos, tailPos, null, null);
	}

	/**
	 * 车厢可见性判定（高性能剔除路径）：优先使用 MTR 真实模型部件包围盒 + 车厢渲染矩阵
	 * （模型局部空间的逐部件射线-AABB 深度判定）；模型数据不可用时回退估算车厢 OBB。
	 */
	public Boolean s1mtr$testCarVisible(
			MinecraftClient client, Vec3d camPos,
			double cx, double cy, double cz,
			double carLength, double carWidth,
			Vector headPos, Vector tailPos,
			List<double[]> modelBoxes, Matrix4f modelToWorld
	) {
		if (!depthReady) {
			return null;
		}
		// 超远距离直接判不可见，与旧射线逻辑的 CULL_DIST_SQ 一致
		final double dx = camPos.x - cx;
		final double dy = camPos.y - cy;
		final double dz = camPos.z - cz;
		if (dx * dx + dy * dy + dz * dz > MAX_DIST_SQ) {
			return false;
		}

		s1mtr$readback();
		if (!depthReady) {
			return null;
		}
		if (modelBoxes != null && !modelBoxes.isEmpty() && modelToWorld != null) {
			// 有真实模型几何时以模型判定为准：不再用估算车厢盒兜底。
			// 估算盒贴车时会因相机落在盒内（射线入射距离恒为 0）而把屏外车厢判成可见。
			return s1mtr$carModelVisible(modelBoxes, modelToWorld);
		}
		return s1mtr$carRegionVisible(cx, cy, cz, carLength, carWidth, headPos, tailPos);
	}

	/** 单位模型矩阵：体积判定复用到纯世界坐标盒时使用（局部盒 == 世界盒）。 */
	private static final Matrix4f IDENTITY = new Matrix4f();

	/**
	 * 大模型部件数阈值：精细 bbmodel（如 a_train 数百个 element）在低分深度图上
	 * 单个细部件的投影可能不足一个深度像素，逐部件采样易漏判；且并集盒是空心车体的
	 * 虚假实心表面，入射面被挡时可能把真实露出的部件一起否掉。超过该阈值时对并集盒
	 * 否定结果做一次放宽复核，宁可漏剔也绝不误剔大模型。
	 */
	private static final int LARGE_MODEL_BOX_COUNT = 64;

	/**
	 * 基于 MTR 真实模型几何的体积可见性判定：
	 * 把相机位置与每像素视线变换到模型局部空间，对模型各部件 AABB（来自
	 * DynamicVehicleModel 的 ModelProperties 部件框）做 slab 求交，取入射沿相机前向距离，
	 * 与低分地形深度比较；存在任一像素使模型表面在地形之前/天空即判可见。
	 * 先对全部部件的并集盒做一次快速判定：并集盒都不可见则整车必不可见，省掉逐部件扫描。
	 */
	private boolean s1mtr$carModelVisible(List<double[]> boxes, Matrix4f modelToWorld) {
		final Matrix4f inv;
		try {
			inv = new Matrix4f(modelToWorld).invert();
		} catch (Throwable ignored) {
			return true; // 矩阵不可逆等异常：fail-open，绝不误剔
		}
		final Vector4f camLocal = new Vector4f((float) camX, (float) camY, (float) camZ, 1.0f);
		inv.transform(camLocal);
		final double oX = camLocal.x, oY = camLocal.y, oZ = camLocal.z;

		// 世界视线方向（nx*rayA + ny*rayB + rayC，t 为相机前向距离）转到局部空间
		final Vector4f la = new Vector4f(rayAx, rayAy, rayAz, 0.0f);
		inv.transform(la);
		final Vector4f lb = new Vector4f(rayBx, rayBy, rayBz, 0.0f);
		inv.transform(lb);
		final Vector4f lc = new Vector4f(rayCx, rayCy, rayCz, 0.0f);
		inv.transform(lc);

		final float m22 = projectionMatrix.m22();
		final float m32 = projectionMatrix.m32();

		// 并集盒：用于遮挡场景的快速否定（并集不可见 → 任何部件都不可见）
		double uMinX = Double.POSITIVE_INFINITY, uMinY = Double.POSITIVE_INFINITY, uMinZ = Double.POSITIVE_INFINITY;
		double uMaxX = Double.NEGATIVE_INFINITY, uMaxY = Double.NEGATIVE_INFINITY, uMaxZ = Double.NEGATIVE_INFINITY;
		for (double[] b : boxes) {
			if (b == null || b.length < 6) {
				continue;
			}
			if (b[0] < uMinX) uMinX = b[0];
			if (b[1] < uMinY) uMinY = b[1];
			if (b[2] < uMinZ) uMinZ = b[2];
			if (b[3] > uMaxX) uMaxX = b[3];
			if (b[4] > uMaxY) uMaxY = b[4];
			if (b[5] > uMaxZ) uMaxZ = b[5];
		}
		if (uMinX > uMaxX) {
			return true;
		}
		final double[] union = {uMinX, uMinY, uMinZ, uMaxX, uMaxY, uMaxZ};
		// 并集盒：快速否定（并集不可见 → 任何部件都不可见）；并集可见时逐真实部件确认
		if (!s1mtr$localBoxVisible(union, modelToWorld, oX, oY, oZ,
				la.x, la.y, la.z, lb.x, lb.y, lb.z, lc.x, lc.y, lc.z, m22, m32)) {
			// 大模型保护：并集盒是空心车体（车顶/地板/侧墙/端墙围成的壳）的虚假实心盒，
			// 其入射面落在空气处时会被地形误挡；细部件投影又可能小于一个深度像素。
			// 对部件数超阈值的模型放宽容差复核，只要有一线露出就不剔，避免大模型整列消失。
			if (boxes.size() >= LARGE_MODEL_BOX_COUNT
					&& s1mtr$localBoxVisible(union, modelToWorld, oX, oY, oZ,
					la.x, la.y, la.z, lb.x, lb.y, lb.z, lc.x, lc.y, lc.z, m22, m32, 4.0)) {
				return true;
			}
			return false;
		}
		for (int i = 0; i < boxes.size(); i++) {
			final double[] b = boxes.get(i);
			if (b == null || b.length < 6) {
				continue;
			}
			if (s1mtr$localBoxVisible(b, modelToWorld, oX, oY, oZ,
					la.x, la.y, la.z, lb.x, lb.y, lb.z, lc.x, lc.y, lc.z, m22, m32)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 世界 AABB 的体积可见性判定——与列车 {@code s1mtr$carModelVisible} 完全同一套逐像素
	 * 视线-AABB slab 求交（只是把模型矩阵换成单位矩阵，局部盒即世界盒）。
	 * <p>
	 * 供装饰/静态物件复用：点采样（9 点）会把"柱子之间整片可见"的大装饰误判成整件被挡，
	 * 统一到体积判定后，装饰与列车、灰度深度图三者同口径。
	 *
	 * @return {@code null} = 深度不可用（调用方回退射线/点采样）；true/false = 可见/被挡
	 */
	public Boolean s1mtr$testWorldBoxVisible(MinecraftClient client, Vec3d camPos,
											 double minX, double minY, double minZ,
											 double maxX, double maxY, double maxZ) {
		if (!depthReady || depthBuffer == null || client == null) {
			return null;
		}
		// 注意："相机在方块内直接放行"只属于射线剔除路径的保护——DDA 从相机出发、起点落在
		// 方块内会立刻命中自身而误判为遮挡。深度路径逐像素比较，不存在该问题，故不再放行。
		final double dx = camPos.x - (minX + maxX) * 0.5;
		final double dy = camPos.y - (minY + maxY) * 0.5;
		final double dz = camPos.z - (minZ + maxZ) * 0.5;
		if (dx * dx + dy * dy + dz * dz > MAX_DIST_SQ) {
			return false;
		}
		s1mtr$readback();
		if (!depthReady) {
			return null;
		}
		final double[] box = {minX, minY, minZ, maxX, maxY, maxZ};
		// 逐像素复核的代价上限：屏幕足迹过大时不做扫描，直接按可见处理。
		// 大件（雨棚/整排接触网）本来就不该靠低分点采样剔，宁可多渲染也绝不误剔。
		if (s1mtr$screenAreaPixels(box) > MAX_VERIFY_PIXELS) {
			return true;
		}
		return s1mtr$localBoxVisible(box, IDENTITY,
				camX, camY, camZ,
				rayAx, rayAy, rayAz, rayBx, rayBy, rayBz, rayCx, rayCy, rayCz,
				projectionMatrix.m22(), projectionMatrix.m32());
	}

	/** 体积复核的屏幕足迹上限（低分缓冲像素数）；超过则不做逐像素扫描。 */
	private static final int MAX_VERIFY_PIXELS = 16384;

	/**
	 * 世界盒投影到深度缓冲后的像素数（仅用于给逐像素复核设代价上限）。
	 * 跨近平面时返回 {@link Integer#MAX_VALUE}（等效"不复核"）。
	 */
	private int s1mtr$screenAreaPixels(double[] box) {
		float nxMin = Float.POSITIVE_INFINITY, nxMax = Float.NEGATIVE_INFINITY;
		float nyMin = Float.POSITIVE_INFINITY, nyMax = Float.NEGATIVE_INFINITY;
		int inFront = 0, behind = 0;
		final Vector4f clip = new Vector4f();
		for (int i = 0; i < 8; i++) {
			clip.set((float) ((i & 1) == 0 ? box[0] : box[3]) - (float) camX,
					(float) ((i & 2) == 0 ? box[1] : box[4]) - (float) camY,
					(float) ((i & 4) == 0 ? box[2] : box[5]) - (float) camZ, 1.0f);
			viewRotation.transform(clip);
			projectionMatrix.transform(clip);
			if (clip.w <= 1.0e-3f) {
				behind++;
				continue;
			}
			inFront++;
			final float invW = 1.0f / clip.w;
			final float nx = clip.x * invW;
			final float ny = clip.y * invW;
			if (nx < nxMin) nxMin = nx;
			if (nx > nxMax) nxMax = nx;
			if (ny < nyMin) nyMin = ny;
			if (ny > nyMax) nyMax = ny;
		}
		if (inFront == 0) {
			return 0;
		}
		if (behind > 0) {
			return Integer.MAX_VALUE;
		}
		final int x0 = MathHelper.clamp((int) Math.floor((nxMin * 0.5f + 0.5f) * bufWidth), 0, bufWidth - 1);
		final int x1 = MathHelper.clamp((int) Math.ceil((nxMax * 0.5f + 0.5f) * bufWidth), 0, bufWidth - 1);
		final int y0 = MathHelper.clamp((int) Math.floor((nyMin * 0.5f + 0.5f) * bufHeight), 0, bufHeight - 1);
		final int y1 = MathHelper.clamp((int) Math.ceil((nyMax * 0.5f + 0.5f) * bufHeight), 0, bufHeight - 1);
		return Math.max(0, (x1 - x0 + 1)) * Math.max(0, (y1 - y0 + 1));
	}

	/**
	 * 单个模型局部 AABB 在低分深度图中是否至少有一个可见像素。
	 * 角点投影求屏幕矩形（跨近平面时扫整屏），矩形内逐像素射线与局部 AABB 做 slab 求交，
	 * 入射距离早于该像素地形深度（或天空）即返回 true。
	 */
	private boolean s1mtr$localBoxVisible(
			double[] b, Matrix4f modelToWorld,
			double oX, double oY, double oZ,
			double laX, double laY, double laZ,
			double lbX, double lbY, double lbZ,
			double lcX, double lcY, double lcZ,
			float m22, float m32
	) {
		return s1mtr$localBoxVisible(b, modelToWorld, oX, oY, oZ,
				laX, laY, laZ, lbX, lbY, lbZ, lcX, lcY, lcZ, m22, m32, 1.0);
	}

	/** tolScale：遮挡容差倍率，大模型保守复核时放大，减少误剔。 */
	private boolean s1mtr$localBoxVisible(
			double[] b, Matrix4f modelToWorld,
			double oX, double oY, double oZ,
			double laX, double laY, double laZ,
			double lbX, double lbY, double lbZ,
			double lcX, double lcY, double lcZ,
			float m22, float m32, double tolScale
	) {
		float nxMin = Float.POSITIVE_INFINITY, nxMax = Float.NEGATIVE_INFINITY;
		float nyMin = Float.POSITIVE_INFINITY, nyMax = Float.NEGATIVE_INFINITY;
		int inFront = 0, behind = 0;
		final Vector4f world = new Vector4f();
		final Vector4f clip = new Vector4f();
		for (int i = 0; i < 8; i++) {
			final float lx = (float) ((i & 1) == 0 ? b[0] : b[3]);
			final float ly = (float) ((i & 2) == 0 ? b[1] : b[4]);
			final float lz = (float) ((i & 4) == 0 ? b[2] : b[5]);
			world.set(lx, ly, lz, 1.0f);
			modelToWorld.transform(world);
			clip.set((float) (world.x - camX), (float) (world.y - camY), (float) (world.z - camZ), 1.0f);
			viewRotation.transform(clip);
			projectionMatrix.transform(clip);
			if (clip.w <= 1.0e-3f) {
				behind++;
				continue;
			}
			inFront++;
			final float invW = 1.0f / clip.w;
			final float nx = clip.x * invW;
			final float ny = clip.y * invW;
			if (nx < nxMin) nxMin = nx;
			if (nx > nxMax) nxMax = nx;
			if (ny < nyMin) nyMin = ny;
			if (ny > nyMax) nyMax = ny;
		}
		if (inFront == 0) {
			return false;
		}
		final boolean straddles = behind > 0;
		if (!straddles && (nxMin > 1.0f || nxMax < -1.0f || nyMin > 1.0f || nyMax < -1.0f)) {
			return false;
		}
		final int x0 = straddles ? 0
				: MathHelper.clamp((int) Math.floor((nxMin * 0.5f + 0.5f) * bufWidth - 0.5f), 0, bufWidth - 1);
		final int x1 = straddles ? bufWidth - 1
				: MathHelper.clamp((int) Math.ceil((nxMax * 0.5f + 0.5f) * bufWidth - 0.5f), 0, bufWidth - 1);
		final int y0 = straddles ? 0
				: MathHelper.clamp((int) Math.floor((nyMin * 0.5f + 0.5f) * bufHeight - 0.5f), 0, bufHeight - 1);
		final int y1 = straddles ? bufHeight - 1
				: MathHelper.clamp((int) Math.ceil((nyMax * 0.5f + 0.5f) * bufHeight - 0.5f), 0, bufHeight - 1);

		final float invW2 = 2.0f / bufWidth;
		final float invH2 = 2.0f / bufHeight;
		for (int py = y0; py <= y1; py++) {
			final double ny = (py + 0.5f) * invH2 - 1.0f;
			final int row = py * bufWidth;
			for (int px = x0; px <= x1; px++) {
				final double nx = (px + 0.5f) * invW2 - 1.0f;
				final double dirX = nx * laX + ny * lbX + lcX;
				final double dirY = nx * laY + ny * lbY + lcY;
				final double dirZ = nx * laZ + ny * lbZ + lcZ;
				final double entry = s1mtr$rayBoxEntry(oX, oY, oZ, dirX, dirY, dirZ, b);
				if (Double.isNaN(entry)) {
					continue;
				}
				final float d = depthBuffer.get(row + px);
				if (d >= 1.0f) {
					return true;
				}
				final float ndcZ = d * 2.0f - 1.0f;
				final float denom = m22 + ndcZ;
				final double terrain = denom < -1.0e-7f ? (double) m32 / denom : 1.0e7;
				final double tol = (0.05 + Math.min(terrain, 1.0e4) * 0.002) * tolScale;
				if (entry < terrain + tol) {
					return true;
				}
			}
		}
		// 亚像素/细长部件保护：投影矩形某一边 ≤2 个低分像素时，像素中心射线可能整体错过
		// 倾斜或极细的真实 AABB（远处小部件/扶手/端墙细节被误剔）；按像素足迹外扩盒后重采样。
		if ((x1 - x0) <= 1 || (y1 - y0) <= 1) {
			return s1mtr$thinBoxVisible(b, modelToWorld, oX, oY, oZ,
					laX, laY, laZ, lbX, lbY, lbZ, lcX, lcY, lcZ, m22, m32, tolScale, x0, x1, y0, y1);
		}
		return false;
	}

	/**
	 * 细长/亚像素部件兜底：取投影矩形中心与四角（去重后最多 5 个采样像素），把局部 AABB
	 * 按该像素足迹外扩后与像素中心射线求交；任一采样像素看到盒表面早于该像素地形（或天空）即可见。
	 */
	private boolean s1mtr$thinBoxVisible(
			double[] b, Matrix4f modelToWorld,
			double oX, double oY, double oZ,
			double laX, double laY, double laZ,
			double lbX, double lbY, double lbZ,
			double lcX, double lcY, double lcZ,
			float m22, float m32, double tolScale,
			int x0, int x1, int y0, int y1
	) {
		final double cxL = (b[0] + b[3]) * 0.5;
		final double cyL = (b[1] + b[4]) * 0.5;
		final double czL = (b[2] + b[5]) * 0.5;
		final Vector4f world = new Vector4f((float) cxL, (float) cyL, (float) czL, 1.0f);
		modelToWorld.transform(world);
		final Vector4f view = new Vector4f((float) (world.x - camX), (float) (world.y - camY), (float) (world.z - camZ), 1.0f);
		viewRotation.transform(view);
		final double front = -view.z;
		if (front <= 0.05) {
			return false;
		}
		final double maxLa = Math.max(Math.abs(laX), Math.max(Math.abs(laY), Math.abs(laZ)));
		final double maxLb = Math.max(Math.abs(lbX), Math.max(Math.abs(lbY), Math.abs(lbZ)));
		// 1.5 像素足迹（覆盖半像素中心偏差与投影舍入）
		final double margin = front * (maxLa * (1.5 / bufWidth) + maxLb * (1.5 / bufHeight)) + 0.01;
		final double[] eb = {b[0] - margin, b[1] - margin, b[2] - margin, b[3] + margin, b[4] + margin, b[5] + margin};
		final int mx = (x0 + x1) >> 1;
		final int my = (y0 + y1) >> 1;
		final int[][] samples = {
				{mx, my}, {x0, y0}, {x1, y0}, {x0, y1}, {x1, y1}
		};
		final float invW2 = 2.0f / bufWidth;
		final float invH2 = 2.0f / bufHeight;
		for (int[] s : samples) {
			final int px = MathHelper.clamp(s[0], 0, bufWidth - 1);
			final int py = MathHelper.clamp(s[1], 0, bufHeight - 1);
			final double nx = (px + 0.5f) * invW2 - 1.0f;
			final double ny = (py + 0.5f) * invH2 - 1.0f;
			final double dirX = nx * laX + ny * lbX + lcX;
			final double dirY = nx * laY + ny * lbY + lcY;
			final double dirZ = nx * laZ + ny * lbZ + lcZ;
			double entry = s1mtr$rayBoxEntry(oX, oY, oZ, dirX, dirY, dirZ, eb);
			if (Double.isNaN(entry)) {
				entry = front;
			}
			final float d = depthBuffer.get(py * bufWidth + px);
			if (d >= 1.0f) {
				return true;
			}
			final float ndcZ = d * 2.0f - 1.0f;
			final float denom = m22 + ndcZ;
			final double terrain = denom < -1.0e-7f ? (double) m32 / denom : 1.0e7;
			final double tol = (0.05 + Math.min(terrain, 1.0e4) * 0.002) * tolScale;
			if (entry < terrain + tol) {
				return true;
			}
		}
		return false;
	}

	/** 射线与轴对齐盒 slab 求交：返回入射 t（>=0），未命中返回 NaN。 */
	private static double s1mtr$rayBoxEntry(
			double ox, double oy, double oz, double dx, double dy, double dz, double[] b
	) {
		double tMin = Double.NEGATIVE_INFINITY, tMax = Double.POSITIVE_INFINITY;
		// X
		if (Math.abs(dx) < 1.0e-12) {
			if (ox < b[0] || ox > b[3]) return Double.NaN;
		} else {
			double t1 = (b[0] - ox) / dx;
			double t2 = (b[3] - ox) / dx;
			if (t1 > t2) { final double t = t1; t1 = t2; t2 = t; }
			if (t1 > tMin) tMin = t1;
			if (t2 < tMax) tMax = t2;
			if (tMin > tMax) return Double.NaN;
		}
		// Y
		if (Math.abs(dy) < 1.0e-12) {
			if (oy < b[1] || oy > b[4]) return Double.NaN;
		} else {
			double t1 = (b[1] - oy) / dy;
			double t2 = (b[4] - oy) / dy;
			if (t1 > t2) { final double t = t1; t1 = t2; t2 = t; }
			if (t1 > tMin) tMin = t1;
			if (t2 < tMax) tMax = t2;
			if (tMin > tMax) return Double.NaN;
		}
		// Z
		if (Math.abs(dz) < 1.0e-12) {
			if (oz < b[2] || oz > b[5]) return Double.NaN;
		} else {
			double t1 = (b[2] - oz) / dz;
			double t2 = (b[5] - oz) / dz;
			if (t1 > t2) { final double t = t1; t1 = t2; t2 = t; }
			if (t1 > tMin) tMin = t1;
			if (t2 < tMax) tMax = t2;
			if (tMin > tMax) return Double.NaN;
		}
		if (tMax < 0.0) {
			return Double.NaN;
		}
		return Math.max(tMin, 0.0);
	}

	/** 每帧惰性整块回读低分深度（最多一次），失败则标记本帧不可用。 */
	private void s1mtr$readback() {
		if (!depthReady || readbackDone) {
			return;
		}
		readbackDone = true;
		try {
			final int need = bufWidth * bufHeight;
			if (depthBuffer == null || depthBuffer.capacity() < need) {
				depthBytes = ByteBuffer.allocateDirect(need * 4).order(ByteOrder.nativeOrder());
				depthBuffer = depthBytes.asFloatBuffer();
			}
			final int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
			depthBytes.clear();
			GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, depthTarget.fbo);
			GlStateManager._readPixels(0, 0, bufWidth, bufHeight,
					GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, depthBytes);
			GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
			depthBuffer.clear();
			// 调试：把刚回读的深度转成灰度纹理（HUD 全屏显示用）
			s1mtr$updateDebugDepthTexture();
		} catch (Throwable t) {
			depthReady = false;
			if (S1mtrConfig.debugMode() && !depthReadbackFailLogged) {
				depthReadbackFailLogged = true;
				top.s1metro.s1mtr.S1mtraddon.LOGGER.warn("[s1depth] 深度回读失败，灰度深度图/高性能剔除不可用: {}", t.toString());
			}
		}
	}

	/** 车厢包围盒上沿（相对渲染锚点 cy）：贴合车厢实际几何，不再外扩（外扩会让近距离投影矩形越过遮挡物边缘导致漏剔）。 */
	private static final double CAR_BOX_TOP = 1.5;
	/** 车厢包围盒下沿（相对渲染锚点 cy）：贴合车厢实际几何。 */
	private static final double CAR_BOX_BOTTOM = -1.0;
	/**
	 * 车厢包围盒两端各向中间收窄 0.25 格：总渲染车长 = 实际车长 - 0.5 格，
	 * 与旧检查点口径（CAR_LENGTH_INSET = 0.5）一致。端面不超出车体实际端点，
	 * 避免贴脸时端部越过遮挡物边缘造成漏剔。
	 */
	private static final double CAR_BOX_INSET = 0.25;

	/**
	 * 车厢包围盒 8 个角的世界坐标，与 {@link #s1mtr$carRegionVisible} 的深度判定完全同口径。
	 * 角点索引位：bit0 = ±halfLen（头尾），bit1 = 上沿/下沿，bit2 = ±halfWidth（左右）。
	 * 同时供 {@code /s1ray freeze} 在深度模式下画包围盒线框，保证可视化与判定不漂移。
	 *
	 * @return double[8][3]，每个元素为 {x, y, z}
	 */
	public static double[][] s1mtr$getCarBoxCorners(
			double cx, double cy, double cz,
			double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		// 车厢轴向取头尾 bogie 连线；头尾缺失时退化为固定轴向（保守，不影响可见判定方向）
		double ux = 1.0, uz = 0.0;
		if (headPos != null && tailPos != null) {
			final double hdx = tailPos.x() - headPos.x();
			final double hdz = tailPos.z() - headPos.z();
			final double hLen = Math.sqrt(hdx * hdx + hdz * hdz);
			if (hLen > 1e-6) {
				ux = hdx / hLen;
				uz = hdz / hLen;
			}
		}
		// 两端各收窄 0.25 格（总长 -0.5），与旧检查点口径一致
		double halfLen = Math.max(0.0, carLength - 0.5) / 2.0;
		double halfWidth = Math.max(0.0, carWidth) / 2.0;
		if (halfLen <= 0.0) {
			halfLen = 1.5;
		}
		if (halfWidth <= 0.0) {
			halfWidth = 1.4;
		}
		final double rx = -uz, rz = ux;

		final double[][] corners = new double[8][3];
		for (int i = 0; i < 8; i++) {
			final double ax = (i & 1) == 0 ? -halfLen : halfLen;
			final double ay = (i & 2) == 0 ? CAR_BOX_BOTTOM : CAR_BOX_TOP;
			final double aw = (i & 4) == 0 ? -halfWidth : halfWidth;
			corners[i][0] = cx + ux * ax + rx * aw;
			corners[i][1] = cy + ay;
			corners[i][2] = cz + uz * ax + rz * aw;
		}
		return corners;
	}

	/**
	 * 轨道段体积深度判定：深度模式下与调试红/绿线框共用同一份低分深度缓冲与同一套
	 * “任一像素入射面在地形之前即可见”口径，解决此前 DDA 抬升采样与深度显示不一致
	 * （屏幕内判定区域全红却不剔除 / 部分露出却被剔除）的问题。
	 * <p>
	 * 轨道段按真实渲染几何构造有向盒：中轴沿轨道走向，横向覆盖两端角点，
	 * 高度取两端高度差并额外放宽（道床/枕木厚度），保守避免误剔。
	 *
	 * @return true=可见；false=完全遮挡；null=深度不可用，调用方回退 DDA
	 */
	public Boolean s1mtr$railSegmentVisible(
			double rearAx, double rearAz, double rearBx, double rearBz,
			double frontAx, double frontAz, double frontBx, double frontBz,
			double rearY, double frontY
	) {
		if (!depthReady) {
			return null;
		}
		s1mtr$readback();
		if (!depthReady || depthBuffer == null) {
			return null;
		}
		// 轨道段判定用**整段轴对齐 AABB**（正交包围框），而不是沿走向的窄 OBB：
		// MTR 传入的 4 个角点只是金属轨的左右边界，道床/枕木比它更宽；高度上它只描述轨道顶面，
		// 而轨道模型是有实体高度的（道砟、桥面、侧线高架/接触网结构）。窄盒/薄片会让判定
		// 明显小于真实模型，表现为"只有中间一条被剔、两侧/上方模型还在渲染"。
		final double padXZ = TrainCullingService.RAIL_BOX_SIDE;
		final double padYUp = TrainCullingService.RAIL_BOX_UP;
		final double padYDown = TrainCullingService.RAIL_BOX_DOWN;
		final double minX = Math.min(Math.min(rearAx, rearBx), Math.min(frontAx, frontBx)) - padXZ;
		final double maxX = Math.max(Math.max(rearAx, rearBx), Math.max(frontAx, frontBx)) + padXZ;
		final double minZ = Math.min(Math.min(rearAz, rearBz), Math.min(frontAz, frontBz)) - padXZ;
		final double maxZ = Math.max(Math.max(rearAz, rearBz), Math.max(frontAz, frontBz)) + padXZ;
		final double minY = Math.min(rearY, frontY) - padYDown;
		final double maxY = Math.max(rearY, frontY) + padYUp;
		return s1mtr$testWorldBoxVisible(MinecraftClient.getInstance(),
				new Vec3d(camX, camY, camZ), minX, minY, minZ, maxX, maxY, maxZ);
	}

	/**
	 * 通用有向盒体积深度判定：8 角投影求屏幕矩形（跨近平面扫整屏），逐像素射线与盒做
	 * slab 求交，入射距离早于地形（或天空）即判可见。车厢与轨道段共用，保证判定口径一致。
	 */
	private boolean s1mtr$obbVisible(
			double[][] corners, double cx, double cy, double cz,
			double ux, double uz, double rx, double rz,
			double halfU, double halfR, double halfY
	) {
		float nxMin = Float.POSITIVE_INFINITY, nxMax = Float.NEGATIVE_INFINITY;
		float nyMin = Float.POSITIVE_INFINITY, nyMax = Float.NEGATIVE_INFINITY;
		int inFront = 0, behind = 0;
		final Vector4f clip = new Vector4f();
		for (int i = 0; i < 8; i++) {
			clip.set((float) (corners[i][0] - camX), (float) (corners[i][1] - camY),
					(float) (corners[i][2] - camZ), 1.0f);
			viewRotation.transform(clip);
			projectionMatrix.transform(clip);
			if (clip.w <= 1.0e-3f) {
				behind++;
				continue;
			}
			inFront++;
			final float invW = 1.0f / clip.w;
			final float nx = clip.x * invW, ny = clip.y * invW;
			if (nx < nxMin) nxMin = nx;
			if (nx > nxMax) nxMax = nx;
			if (ny < nyMin) nyMin = ny;
			if (ny > nyMax) nyMax = ny;
		}
		if (inFront == 0) {
			return false;
		}
		final boolean straddles = behind > 0;
		if (!straddles && (nxMin > 1.0f || nxMax < -1.0f || nyMin > 1.0f || nyMax < -1.0f)) {
			return false;
		}
		final int x0 = straddles ? 0
				: MathHelper.clamp((int) Math.floor((nxMin * 0.5f + 0.5f) * bufWidth - 0.5f), 0, bufWidth - 1);
		final int x1 = straddles ? bufWidth - 1
				: MathHelper.clamp((int) Math.ceil((nxMax * 0.5f + 0.5f) * bufWidth - 0.5f), 0, bufWidth - 1);
		final int y0 = straddles ? 0
				: MathHelper.clamp((int) Math.floor((nyMin * 0.5f + 0.5f) * bufHeight - 0.5f), 0, bufHeight - 1);
		final int y1 = straddles ? bufHeight - 1
				: MathHelper.clamp((int) Math.ceil((nyMax * 0.5f + 0.5f) * bufHeight - 0.5f), 0, bufHeight - 1);

		final double ox = camX - cx, oy = camY - cy, oz = camZ - cz;
		final double oU = ox * ux + oz * uz;
		final double oR = ox * rx + oz * rz;
		final double aU = rayAx * ux + rayAz * uz, bU = rayBx * ux + rayBz * uz, cU = rayCx * ux + rayCz * uz;
		final double aR = rayAx * rx + rayAz * rz, bR = rayBx * rx + rayBz * rz, cR = rayCx * rx + rayCz * rz;
		final double aY = rayAy, bY = rayBy, cY = rayCy;
		final float m22 = projectionMatrix.m22();
		final float m32 = projectionMatrix.m32();
		final float invW2 = 2.0f / bufWidth;
		final float invH2 = 2.0f / bufHeight;
		for (int py = y0; py <= y1; py++) {
			final double ny = (py + 0.5) * invH2 - 1.0;
			final int row = py * bufWidth;
			for (int px = x0; px <= x1; px++) {
				final double nx = (px + 0.5) * invW2 - 1.0;
				final double dU = nx * aU + ny * bU + cU;
				final double dR = nx * aR + ny * bR + cR;
				final double dY = nx * aY + ny * bY + cY;
				double tMin = Double.NEGATIVE_INFINITY, tMax = Double.POSITIVE_INFINITY;
				if (Math.abs(dU) < 1.0e-12) {
					if (oU < -halfU || oU > halfU) continue;
				} else {
					double t1 = (-halfU - oU) / dU, t2 = (halfU - oU) / dU;
					if (t1 > t2) { final double t = t1; t1 = t2; t2 = t; }
					if (t1 > tMin) tMin = t1;
					if (t2 < tMax) tMax = t2;
					if (tMin > tMax) continue;
				}
				if (Math.abs(dR) < 1.0e-12) {
					if (oR < -halfR || oR > halfR) continue;
				} else {
					double t1 = (-halfR - oR) / dR, t2 = (halfR - oR) / dR;
					if (t1 > t2) { final double t = t1; t1 = t2; t2 = t; }
					if (t1 > tMin) tMin = t1;
					if (t2 < tMax) tMax = t2;
					if (tMin > tMax) continue;
				}
				if (Math.abs(dY) < 1.0e-12) {
					if (oy < -halfY || oy > halfY) continue;
				} else {
					double t1 = (-halfY - oy) / dY, t2 = (halfY - oy) / dY;
					if (t1 > t2) { final double t = t1; t1 = t2; t2 = t; }
					if (t1 > tMin) tMin = t1;
					if (t2 < tMax) tMax = t2;
					if (tMin > tMax) continue;
				}
				if (tMax < 0.0) {
					continue;
				}
				final double entry = Math.max(tMin, 0.0);
				final float d = depthBuffer.get(row + px);
				if (d >= 1.0f) {
					return true;
				}
				final float ndcZ = d * 2.0f - 1.0f;
				final float denom = m22 + ndcZ;
				final double terrain = denom < -1.0e-7f ? (double) m32 / denom : 1.0e7;
				final double tol = 0.05 + Math.min(terrain, 1.0e4) * 0.002;
				if (entry < terrain + tol) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * 车厢整体体积深度判定（无检查点、非“线条/角点”近似）：
	 * 对包围盒投影覆盖的每个低分深度像素，从相机沿该像素视线与车厢 OBB（有向包围盒）做精确求交，
	 * 取射线进入车厢表面的深度 {@code entryDepth}，再与该像素地形深度比较：
	 * <ul>
	 *   <li>像素是天空（深度 = 1.0）且视线命中车厢 → 可见；</li>
	 *   <li>存在任一像素使 {@code entryDepth < terrainDepth + tol}（车厢表面在地形之前）→ 可见；</li>
	 *   <li>所有覆盖像素的地形都比车厢入射面更近 → 整车被遮挡 → 剔除。</li>
	 * </ul>
	 * 真正的体积判定：不再用 8 个角点拼出的屏幕矩形或车厢中心单点深度作基准，
	 * 贴脸/站在车内时相机到车厢入射面距离接近 0，必然判可见，不会被墙误剔。
	 * <p>
	 * 近平面处理：8 个角点全在近平面之后（相机后方）→ 直接判不可见；
	 * 部分在前部分在后（盒体跨越近平面/包住相机）→ 仅前方角点的 NDC 矩形不可信，
	 * 改为扫描整个低分深度缓冲做同一套逐像素射线-OBB 求交，体积可见性照样准确，
	 * 不会把视角外的车厢误判为可见、也不会把贴脸车厢误剔。
	 */
	private boolean s1mtr$carRegionVisible(
			double cx, double cy, double cz,
			double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		// 与调试线框共用同一套角点计算，避免可视化与判定漂移
		final double[][] corners = s1mtr$getCarBoxCorners(cx, cy, cz, carLength, carWidth, headPos, tailPos);

		float nxMin = Float.POSITIVE_INFINITY, nxMax = Float.NEGATIVE_INFINITY;
		float nyMin = Float.POSITIVE_INFINITY, nyMax = Float.NEGATIVE_INFINITY;
		int inFront = 0, behind = 0;
		final Vector4f clip = new Vector4f();
		for (int i = 0; i < 8; i++) {
			clip.set(
					(float) (corners[i][0] - camX),
					(float) (corners[i][1] - camY),
					(float) (corners[i][2] - camZ),
					1.0f);
			viewRotation.transform(clip);
			projectionMatrix.transform(clip);
			// 角点在近平面之后/相机后方：先计数，不能见到一个就 return true，
			// 否则整车在相机背后（8 角全在后方）也会被判可见、永不剔除。
			if (clip.w <= 1.0e-3f) {
				behind++;
				continue;
			}
			inFront++;
			final float invW = 1.0f / clip.w;
			final float nx = clip.x * invW;
			final float ny = clip.y * invW;
			if (nx < nxMin) nxMin = nx;
			if (nx > nxMax) nxMax = nx;
			if (ny < nyMin) nyMin = ny;
			if (ny > nyMax) nyMax = ny;
		}
		// 8 角全在相机后方/近平面后：整节车厢不在视野前方 → 判不可见
		if (inFront == 0) {
			return false;
		}
		// 部分角点在前、部分在后：盒体跨越近平面（贴脸或包住相机），仅由前方角点得到的
		// NDC 矩形覆盖不了实际投影，不能直接判可见（否则视角外的车体也会永不剔除）；
		// 改为扫描整个屏幕，由下方逐像素射线-OBB 求交给出真实体积可见性。
		final boolean straddlesNearPlane = behind > 0;
		// 完全在视锥外（NDC 矩形不与 [-1,1] 相交）→ 判不可见，与原版视锥剔除一致
		if (!straddlesNearPlane
				&& (nxMin > 1.0f || nxMax < -1.0f || nyMin > 1.0f || nyMax < -1.0f)) {
			return false;
		}

		// 车厢 OBB 轴向与半尺寸（与 getCarBoxCorners 同口径）
		double ux = 1.0, uz = 0.0;
		if (headPos != null && tailPos != null) {
			final double hdx = tailPos.x() - headPos.x();
			final double hdz = tailPos.z() - headPos.z();
			final double hLen = Math.sqrt(hdx * hdx + hdz * hdz);
			if (hLen > 1e-6) {
				ux = hdx / hLen;
				uz = hdz / hLen;
			}
		}
		final double rx = -uz, rz = ux;
		double halfLen = Math.max(0.0, carLength - 0.5) / 2.0;
		if (halfLen <= 0.0) {
			halfLen = 1.5;
		}
		double halfWidth = Math.max(0.0, carWidth) / 2.0;
		if (halfWidth <= 0.0) {
			halfWidth = 1.4;
		}
		final double boxCenterY = cy + (CAR_BOX_TOP + CAR_BOX_BOTTOM) * 0.5;
		final double halfHeight = (CAR_BOX_TOP - CAR_BOX_BOTTOM) * 0.5;

		// 相机到盒中心在车体局部系下的偏移
		final double ox = camX - cx, oy = camY - boxCenterY, oz = camZ - cz;
		final double oU = ox * ux + oz * uz;
		final double oR = ox * rx + oz * rz;

		// 每像素视线方向在车体局部系下的线性系数：dU = nx*aU + ny*bU + cU …
		final double aU = rayAx * ux + rayAz * uz, bU = rayBx * ux + rayBz * uz, cU = rayCx * ux + rayCz * uz;
		final double aR = rayAx * rx + rayAz * rz, bR = rayBx * rx + rayBz * rz, cR = rayCx * rx + rayCz * rz;
		final double aY = rayAy, bY = rayBy, cY = rayCy;

		// 投影矩阵参数：把窗口深度线性化为沿相机前向的距离
		final float m22 = projectionMatrix.m22();
		final float m32 = projectionMatrix.m32();

		// NDC 矩形 → 像素范围（像素中心与 NDC 对齐）；跨越近平面时扫描整屏
		final int x0 = straddlesNearPlane ? 0
				: MathHelper.clamp((int) Math.floor((nxMin * 0.5f + 0.5f) * bufWidth - 0.5f), 0, bufWidth - 1);
		final int x1 = straddlesNearPlane ? bufWidth - 1
				: MathHelper.clamp((int) Math.ceil((nxMax * 0.5f + 0.5f) * bufWidth - 0.5f), 0, bufWidth - 1);
		final int y0 = straddlesNearPlane ? 0
				: MathHelper.clamp((int) Math.floor((nyMin * 0.5f + 0.5f) * bufHeight - 0.5f), 0, bufHeight - 1);
		final int y1 = straddlesNearPlane ? bufHeight - 1
				: MathHelper.clamp((int) Math.ceil((nyMax * 0.5f + 0.5f) * bufHeight - 0.5f), 0, bufHeight - 1);

		final float invW2 = 2.0f / bufWidth;
		final float invH2 = 2.0f / bufHeight;
		for (int py = y0; py <= y1; py++) {
			final float ny = (py + 0.5f) * invH2 - 1.0f;
			final int row = py * bufWidth;
			for (int px = x0; px <= x1; px++) {
				final double nx = (px + 0.5f) * invW2 - 1.0f;
				final double dU = nx * aU + ny * bU + cU;
				final double dR = nx * aR + ny * bR + cR;
				final double dY = nx * aY + ny * bY + cY;
				// 射线与 OBB 求交（slab 法），t 即沿相机前向的深度距离
				double tMin = Double.NEGATIVE_INFINITY, tMax = Double.POSITIVE_INFINITY;
				if (Math.abs(dU) < 1.0e-12) {
					if (oU < -halfLen || oU > halfLen) continue;
				} else {
					double t1 = (-halfLen - oU) / dU;
					double t2 = (halfLen - oU) / dU;
					if (t1 > t2) { final double tmp = t1; t1 = t2; t2 = tmp; }
					if (t1 > tMin) tMin = t1;
					if (t2 < tMax) tMax = t2;
					if (tMin > tMax) continue;
				}
				if (Math.abs(dR) < 1.0e-12) {
					if (oR < -halfWidth || oR > halfWidth) continue;
				} else {
					double t1 = (-halfWidth - oR) / dR;
					double t2 = (halfWidth - oR) / dR;
					if (t1 > t2) { final double tmp = t1; t1 = t2; t2 = tmp; }
					if (t1 > tMin) tMin = t1;
					if (t2 < tMax) tMax = t2;
					if (tMin > tMax) continue;
				}
				if (Math.abs(dY) < 1.0e-12) {
					if (oy < -halfHeight || oy > halfHeight) continue;
				} else {
					double t1 = (-halfHeight - oy) / dY;
					double t2 = (halfHeight - oy) / dY;
					if (t1 > t2) { final double tmp = t1; t1 = t2; t2 = tmp; }
					if (t1 > tMin) tMin = t1;
					if (t2 < tMax) tMax = t2;
					if (tMin > tMax) continue;
				}
				if (tMax < 0.0) {
					continue;
				}
				final double entry = Math.max(tMin, 0.0);
				final float d = depthBuffer.get(row + px);
				if (d >= 1.0f) {
					return true; // 天空：该像素能透过地形看到车厢
				}
				// 窗口深度 → 沿相机前向的地形距离
				final float ndcZ = d * 2.0f - 1.0f;
				final float denom = m22 + ndcZ;
				final double terrain = denom < -1.0e-7f ? (double) m32 / denom : 1.0e7;
				// 容差随距离略放宽，宁可漏剔也不误剔
				final double tol = 0.05 + Math.min(terrain, 1.0e4) * 0.002;
				if (entry < terrain + tol) {
					return true; // 车厢入射面在地形之前
				}
			}
		}
		return false;
	}

	/**
	 * 是否禁用 GPU 深度捕获。
	 * <p>
	 * Sodium 只替换区块渲染，地形仍写进原版主帧缓冲（带深度附件），深度 blit 照常可用；
	 * Iris 只有在<b>真正启用光影包</b>时才会接管帧缓冲与深度（此时读到的是光影管线的中间深度，
	 * 与最终画面不对应）。因此只在 Iris 光影包生效时禁用，Sodium / 未开光影的 Iris 都走深度路径。
	 */
	private static boolean s1mtr$incompatibleRenderer() {
		try {
			if (!net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("iris")) {
				return false;
			}
			return s1mtr$irisShaderPackInUse();
		} catch (Throwable ignored) {
			return true;
		}
	}

	/** 反射查询 Iris 是否正在使用光影包；查询不到时返回 false，让 blit 失败自行 fail-open。 */
	private static boolean s1mtr$irisShaderPackInUse() {
		try {
			final Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
			final Object api = apiClass.getMethod("getInstance").invoke(null);
			return Boolean.TRUE.equals(apiClass.getMethod("isShaderPackInUse").invoke(api));
		} catch (Throwable ignored) {
			return false;
		}
	}

	/**
	 * 调试：把本帧回读的低分深度缓冲转成灰度动态纹理。
	 * 在 {@link #s1mtr$readback()} 末尾调用（仍在同一帧的渲染线程内）。
	 * 深度是非线性的（绝大多数像素挤在 1.0 附近），直接用 d 当灰度会几乎全白，
	 * 因此用捕获的投影矩阵把窗口深度线性化为视空间距离，再按 {@link #DEBUG_DEPTH_VIS_RANGE} 归一化。
	 * <p>
	 * 性能：灰度图仅用于可视化，按 {@link #DEBUG_TEX_MAX_W}/{@link #DEBUG_TEX_MAX_H} 降采样（约 1/8 像素量），
	 * 并把 pow() 预计算成 {@link #DEBUG_GRAY_LUT}，每像素只剩一次查表 + 一次 setColor。
	 */
	private void s1mtr$updateDebugDepthTexture() {
		if (!cpuGrayFallback || !S1mtrConfig.debugDepthRaw()
				|| depthBuffer == null || bufWidth <= 0 || bufHeight <= 0) {
			return;
		}
		try {
			final MinecraftClient client = MinecraftClient.getInstance();
			if (client == null) {
				return;
			}
			// 降采样：保持宽高比，最长边不超过 DEBUG_TEX_MAX_*
			final float scale = Math.min(1.0f,
					Math.min((float) DEBUG_TEX_MAX_W / bufWidth, (float) DEBUG_TEX_MAX_H / bufHeight));
			final int texW = Math.max(1, Math.round(bufWidth * scale));
			final int texH = Math.max(1, Math.round(bufHeight * scale));
			if (debugDepthTexture == null || debugTexW != texW || debugTexH != texH) {
				if (debugDepthTexture != null) {
					debugDepthTexture.close();
				}
				NativeImage image = new NativeImage(texW, texH, false);
				debugDepthTexture = new NativeImageBackedTexture(image);
				debugDepthTextureId = client.getTextureManager().registerDynamicTexture(
						"s1mtr_depth_raw", debugDepthTexture);
				debugTexW = texW;
				debugTexH = texH;
			}

			// 从投影矩阵提取透视项：m22 = -(f+n)/(f-n)，m32 = -2fn/(f-n)（均为负）。
			// clip.z = m22*zEye + m32，clip.w = -zEye（相机前方 zEye<0，故 clip.w>0）；
			// ndcZ = clip.z/clip.w 反解出 zEye = -m32/(m22+ndcZ)，
			// 因此视空间距离 dist = -zEye = m32/(m22+ndcZ)（负/负 = 正）。
			final float m22 = projectionMatrix.m22();
			final float m32 = projectionMatrix.m32();
			final NativeImage image = debugDepthTexture.getImage();
			if (image == null) {
				return;
			}
			final float lutMaxMinus1 = DEBUG_GRAY_LUT_SIZE - 1;
			final float invRange = 1.0f / DEBUG_DEPTH_VIS_RANGE;
			for (int ty = 0; ty < texH; ty++) {
				// glReadPixels 行 0 在底部，NativeImage 行 0 在顶部 → 垂直翻转
				final int imgY = texH - 1 - ty;
				final int srcY = Math.min(bufHeight - 1, (int) ((ty + 0.5f) / texH * bufHeight));
				final int row = srcY * bufWidth;
				for (int tx = 0; tx < texW; tx++) {
					final int srcX = Math.min(bufWidth - 1, (int) ((tx + 0.5f) / texW * bufWidth));
					final float d = depthBuffer.get(row + srcX);
					int gray;
					if (d >= 1.0f) {
						gray = 255; // 天空 = 纯白（与远处地形区分）
					} else {
						final float ndcZ = d * 2.0f - 1.0f;
						final float denom = m22 + ndcZ;
						final float dist = Math.abs(denom) > 1.0e-6f ? (m32 / denom) : DEBUG_DEPTH_VIS_RANGE;
						final float t = MathHelper.clamp(dist * invRange, 0.0f, 1.0f);
						gray = DEBUG_GRAY_LUT[(int) (t * lutMaxMinus1)];
					}
					image.setColor(tx, imgY, 0xFF000000 | (gray << 16) | (gray << 8) | gray);
				}
			}
			debugDepthTexture.upload();
			debugDepthDirty = true;
		} catch (Throwable ignored) {
		}
	}

	/** 灰度深度图归一化距离上限（格）：超过此距离的地形封顶为亮灰（非白），天空才是纯白。 */
	private static final float DEBUG_DEPTH_VIS_RANGE = 64.0f;
	/** 远处地形灰度上限（明显低于 255 的纯白天空，便于区分）。 */
	private static final float DEBUG_DEPTH_GRAY_MAX = 215.0f;

	/**
	 * 调试灰度纹理的最大边长：可视化只需看清深度结构，不必用全分辨率。
	 * 100% 剔除分辨率下主缓冲约 856x519≈44 万像素，逐像素 JNI setColor + pow 每帧数十毫秒；
	 * 缩到 320x180≈5.7 万像素后开销降到约 1/8，肉眼几乎看不出差别。
	 */
	private static final int DEBUG_TEX_MAX_W = 320;
	private static final int DEBUG_TEX_MAX_H = 180;
	/** 灰度查表：把 pow() 从每像素降到启动时一次（索引 = 归一化距离 * (SIZE-1)）。 */
	private static final int DEBUG_GRAY_LUT_SIZE = 4096;
	private static final int[] DEBUG_GRAY_LUT = buildGrayLut();

	private static int[] buildGrayLut() {
		final int[] lut = new int[DEBUG_GRAY_LUT_SIZE];
		for (int i = 0; i < DEBUG_GRAY_LUT_SIZE; i++) {
			final float t = (float) i / (DEBUG_GRAY_LUT_SIZE - 1);
			lut[i] = (int) MathHelper.clamp((float) Math.pow(t, 0.6f) * DEBUG_DEPTH_GRAY_MAX, 0.0f, DEBUG_DEPTH_GRAY_MAX);
		}
		return lut;
	}

	/** 本帧深度缓冲是否可用（高性能剔除 + blit/回读成功）；射线模式调试需走射线口径。 */
	public boolean s1mtr$hasDepth() {
		return depthReady && depthBuffer != null;
	}

	/**
	 * HUD 灰度图采样的深度纹理 id；不可用时返回 0（调用方跳过灰度层）。
	 * <p>
	 * 只返回自建的可采样深度纹理：{@code depthTarget.getDepthAttachment()} 是 renderbuffer，
	 * 当纹理采样会绑到别的名字相同纹理上（表现为"画面套了层灰度滤镜"），不能用于采样。
	 */
	public int s1mtr$getDepthTextureId() {
		return depthReady && grayDepthReady && grayDepthTex != 0 ? grayDepthTex : 0;
	}

	/** 本帧投影矩阵 m22（GPU 深度线性化参数）。 */
	public float s1mtr$projM22() {
		return projectionMatrix.m22();
	}

	/** 本帧投影矩阵 m32（GPU 深度线性化参数）。 */
	public float s1mtr$projM32() {
		return projectionMatrix.m32();
	}

	/** GPU 灰度着色器加载失败时启用 CPU 逐像素回退（有掉帧代价）。 */
	public void s1mtr$enableCpuGrayFallback() {
		cpuGrayFallback = true;
	}

	/** HUD 获取灰度深度纹理；未就绪返回 null。 */
	public Identifier s1mtr$getDebugDepthTextureId() {
		if (!S1mtrConfig.debugDepthRaw() || debugDepthTextureId == null || !debugDepthDirty) {
			return null;
		}
		return debugDepthTextureId;
	}

	/** 灰度深度纹理宽高（供 HUD 铺满绘制时作为 texWidth/texHeight）。 */
	public int s1mtr$getDebugDepthTexWidth() {
		return Math.max(1, debugTexW);
	}

	public int s1mtr$getDebugDepthTexHeight() {
		return Math.max(1, debugTexH);
	}

	/**
	 * 绝对视空间距离（格）：把窗口深度 d 按捕获的投影矩阵线性化为 −z_eye，供 HUD 调试用。
	 * d=1（天空）返回无穷大。
	 */
	public float s1mtr$linearDepth(float d) {
		if (d >= 1.0f) {
			return Float.POSITIVE_INFINITY;
		}
		final float ndcZ = d * 2.0f - 1.0f;
		// 与灰度纹理同口径：dist = m32 / (m22 + ndcZ)，两项皆负 → 正距离。
		final float denom = projectionMatrix.m22() + ndcZ;
		return Math.abs(denom) > 1.0e-6f ? projectionMatrix.m32() / denom : DEBUG_DEPTH_VIS_RANGE * 4.0f;
	}

	/**
	 * 把一组世界坐标的包围盒 8 角投影成屏幕像素坐标（左上原点、窗口缩放坐标系）。
	 * 仅保留 clip.w>0 的角点；返回 null 表示全部在相机后方。供 HUD 在灰度图之上画调试线框。
	 *
	 * @return double[8][3]，每个元素 {screenX, screenY, depth}，depth 为该角点的窗口深度
	 */
	public double[][] s1mtr$projectBoxToScreen(double[][] corners) {
		final MinecraftClient client = MinecraftClient.getInstance();
		if (!frameReady || client == null) {
			return null;
		}
		final int sw = client.getWindow().getScaledWidth();
		final int sh = client.getWindow().getScaledHeight();
		final int count = corners == null ? 0 : corners.length;
		final double[][] out = new double[count][3];
		final Vector4f clip = scratchClip;
		int n = 0;
		for (int i = 0; i < count; i++) {
			clip.set((float)(corners[i][0] - wireCamX), (float)(corners[i][1] - wireCamY),
					(float)(corners[i][2] - wireCamZ), 1.0f);
			wireViewRotation.transform(clip);
			projectionMatrix.transform(clip);
			if (clip.w <= 1.0e-4f) {
				// 后方角点：用同盒中某个前方角点的坐标占位，避免连出错误的长线
				out[i][0] = Double.NaN;
				out[i][1] = Double.NaN;
				out[i][2] = 1.0f;
				continue;
			}
			final float invW = 1.0f / clip.w;
			final float nx = clip.x * invW;
			final float ny = clip.y * invW;
			out[i][0] = (nx * 0.5 + 0.5) * sw;
			out[i][1] = (1.0 - (ny * 0.5 + 0.5)) * sh;
			out[i][2] = MathHelper.clamp(clip.z * invW * 0.5f + 0.5f, 0.0f, 1.0f);
			n++;
		}
		// 若一个前方角都没有，用中心点兜底（在视野外），保证调用方仍能画出一点
		if (n == 0) {
			return null;
		}
		return out;
	}

	/**
	 * 判断一组屏幕角点对应的物件被地形遮挡的比例：8 个角点 + 中心点逐个采样深度图，
	 * 返回被挡住的比例（1 = 全部采样点被挡，0 = 全部可见）。
	 * <p>
	 * 采样点集合与剔除判定（{@code s1mtr$isWorldBoxVisible} 的中心 + 8 角）完全一致，
	 * 因此 HUD 上的颜色/occ 与"是否会被剔除"同口径：<b>occ=1.00 就等价于判定剔除</b>，
	 * 不会再出现"灰度图/框显示没被挡，判定却说遮挡"的错位（旧实现只平摊成 1 个像素）。
	 */
	public float s1mtr$boxOcclusion(double[][] screenBox) {
		if (!depthReady || depthBuffer == null || screenBox == null) {
			return 0.0f;
		}
		final MinecraftClient client = MinecraftClient.getInstance();
		final double sw = client == null ? 1 : client.getWindow().getScaledWidth();
		final double sh = client == null ? 1 : client.getWindow().getScaledHeight();
		int total = 0;
		int occluded = 0;
		double sxSum = 0.0, sySum = 0.0, sDepthSum = 0.0;
		int cnt = 0;
		for (double[] p : screenBox) {
			if (Double.isNaN(p[0])) {
				continue;
			}
			total++;
			sxSum += p[0];
			sySum += p[1];
			sDepthSum += p[2];
			cnt++;
			if (s1mtr$screenPointOccluded(p[0], p[1], p[2], sw, sh)) {
				occluded++;
			}
		}
		if (cnt == 0) {
			return 0.0f;
		}
		// 中心点（角点平均）同样参与：与剔除判定的采样点集合对齐
		total++;
		if (s1mtr$screenPointOccluded(sxSum / cnt, sySum / cnt, sDepthSum / cnt, sw, sh)) {
			occluded++;
		}
		return (float) occluded / (float) Math.max(total, 1);
	}

	/** 单个屏幕采样点是否被更近的地形挡住（与判定完全相同的阈值口径）。 */
	private boolean s1mtr$screenPointOccluded(double screenX, double screenY, double windowDepth,
											  double sw, double sh) {
		final int px = MathHelper.clamp((int) (screenX / sw * bufWidth), 0, bufWidth - 1);
		// 屏幕 Y 向下、缓冲行 Y 向上 → 翻转
		final int py = MathHelper.clamp((int) ((1.0 - screenY / sh) * bufHeight), 0, bufHeight - 1);
		final float terrain = depthBuffer.get(py * bufWidth + px);
		if (terrain >= 1.0f) {
			return false; // 天空 → 可见
		}
		final float wd = (float) windowDepth;
		return terrain < wd - (DEPTH_EPS_BASE + DEPTH_EPS_REL * wd);
	}

	/** 世界坐标包围盒 → 遮挡度（0=完全可见，1=完全遮住），供 3D 线框着色。 */
	public float s1mtr$boxOcclusionWorld(double[][] corners) {
		final double[][] screen = s1mtr$projectBoxToScreen(corners);
		final float base = s1mtr$boxOcclusion(screen);
		if (corners == null || corners.length == 0) {
			return base;
		}
		// 与剔除判定完全同口径：用真实几何盒做一次屏幕体积核对，让 occ 与"是否剔除"一一对应。
		double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
		double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
		for (double[] c : corners) {
			if (c == null || c.length < 3) {
				continue;
			}
			if (c[0] < minX) minX = c[0];
			if (c[1] < minY) minY = c[1];
			if (c[2] < minZ) minZ = c[2];
			if (c[0] > maxX) maxX = c[0];
			if (c[1] > maxY) maxY = c[1];
			if (c[2] > maxZ) maxZ = c[2];
		}
		if (minX > maxX) {
			return base;
		}
		final Vec3d eye = s1mtr$getWireEye();
		if (eye == null) {
			return base;
		}
		final Boolean volumeVisible = s1mtr$testWorldBoxVisible(MinecraftClient.getInstance(), eye,
				minX, minY, minZ, maxX, maxY, maxZ);
		if (volumeVisible == null) {
			return base;
		}
		// 真实几何在屏幕上一个可见像素都没有 → 与判定一致，就是完全遮挡
		if (!volumeVisible) {
			return 1.0f;
		}
		// 有露出：不算完全遮挡（保留一个小于 1 的比例，颜色仍能看出"部分被挡"）
		return Math.min(base, 8.0f / 9.0f);
	}

	/**
	 * 世界坐标点 → {screenX, screenY, windowDepth}（左上原点、缩放窗口坐标系）。
	 * 相机后方（clip.w<=0）返回 null。供线框逐段着色时把棱上的采样点投到屏幕。
	 */
	/** 本帧线框视点是否为 show 目标玩家（非 null 时其遮挡判定须用射线而非本地深度缓冲）。 */
	public Vec3d s1mtr$getTargetEye() {
		return targetEye;
	}

	/** 本帧线框投影所用视点的世界坐标（show 模式下为目标玩家眼位）。 */
	public Vec3d s1mtr$getWireEye() {
		return new Vec3d(wireCamX, wireCamY, wireCamZ);
	}

	public double s1mtr$wireCamX() { return camX; }
	public double s1mtr$wireCamY() { return camY; }
	public double s1mtr$wireCamZ() { return camZ; }

	/** 线框投影实际使用的视点坐标（show 模式为目标玩家眼位，否则为本地相机），避免每次调用分配 Vec3d。 */
	public double s1mtr$wireEyeX() { return wireCamX; }
	public double s1mtr$wireEyeY() { return wireCamY; }
	public double s1mtr$wireEyeZ() { return wireCamZ; }

	/**
	 * 世界方向 → 屏幕方向（左上原点，y 向下），已归一化。
	 * 用于「超视角剔除指示器」：物件在相机背后无法投影时，仍能在屏幕边缘标出其所在方向。
	 */
	public double[] s1mtr$screenDirection(double dx, double dy, double dz) {
		if (!frameReady) {
			return new double[]{0.0, -1.0};
		}
		final Vector4f v = scratchAux;
		v.set((float) dx, (float) dy, (float) dz, 0.0f);
		wireViewRotation.transform(v);
		final double len = Math.hypot(v.x, v.y);
		if (len < 1.0e-6) {
			return new double[]{0.0, -1.0};
		}
		return new double[]{v.x / len, -v.y / len};
	}

	/** 当前世界渲染帧序号（beginFrame 每帧 +1）。 */
	public int s1mtr$frameSerial() {
		return frameSerial;
	}

	/**
	 * 把渲染阶段某矩阵（通常为 {@code matrixStack.peek().getPositionMatrix()}）下的局部点还原成世界坐标。
	 * <p>
	 * 原版世界渲染传入的 MatrixStack 起点是相机视图旋转
	 * {@code R_cam = RotX(pitch)·RotY(yaw+180)}（GameRenderer.renderWorld 乘入），
	 * 方块实体路径再追加 {@code translate(pos - cameraPos)}，MTR 延迟路径（MainRenderer 假实体）
	 * 追加 {@code translate(initialTranslate - cameraPos)}。因此
	 * {@code matrix * local = R_cam · (世界点 - cameraPos)}，即<b>视空间</b>坐标。
	 * 还原世界坐标必须先用 {@code R_cam^-1} 抵消相机旋转，再加 cameraPos；
	 * 少乘逆旋转会让线框随视角旋转而"飞上天 / 背过身也可见"。
	 * <p>
	 * 注意不能用 camera.getRotation() 的共轭代替：该视图旋转含 yaw+180，共轭会差 180°。
	 *
	 * @return false 表示本帧矩阵尚未捕获（调用方跳过本次采样）
	 */
	public boolean s1mtr$viewToWorld(Matrix4f positionMatrix, float lx, float ly, float lz, double[] out) {
		if (!frameReady || positionMatrix == null || out == null) {
			return false;
		}
		final Vector4f v = scratchClip;
		v.set(lx, ly, lz, 1.0f);
		positionMatrix.transform(v);
		// v.xyz 是视空间偏移（已含相机旋转）；先抵消旋转再还原世界坐标
		final Vector4f r = scratchAux;
		r.set(v.x, v.y, v.z, 0.0f);
		viewRotationInverse.transform(r);
		out[0] = camX + r.x;
		out[1] = camY + r.y;
		out[2] = camZ + r.z;
		if (out.length > 5) {
			out[3] = r.x;
			out[4] = r.y;
			out[5] = r.z;
		}
		return true;
	}

	/**
	 * 视空间坐标（已由渲染矩阵变换为相机相对坐标）直接还原为世界坐标，不再套矩阵。
	 * 供顶点级几何捕获使用：{@code VertexConsumer.vertex(x,y,z)} 收到的坐标已包含相机旋转，
	 * 只需用 {@code R_cam^-1} 抵消旋转再加 cameraPos。
	 *
	 * @return false 表示本帧相机矩阵尚未捕获
	 */
	public boolean s1mtr$viewToWorld(double vx, double vy, double vz, double[] out) {
		if (!frameReady || out == null) {
			return false;
		}
		final Vector4f r = scratchCapture;
		r.set((float) vx, (float) vy, (float) vz, 0.0f);
		viewRotationInverse.transform(r);
		out[0] = camX + r.x;
		out[1] = camY + r.y;
		out[2] = camZ + r.z;
		return true;
	}

	/** 本帧相机/投影矩阵是否已捕获。 */
	public boolean s1mtr$isFrameReady() {
		return frameReady;
	}

	/** 本帧主相机世界坐标。 */
	public double s1mtr$camX() {
		return camX;
	}

	public double s1mtr$camY() {
		return camY;
	}

	public double s1mtr$camZ() {
		return camZ;
	}

	public double[] s1mtr$projectPointToScreen(double wx, double wy, double wz) {
		final double[] out = new double[3];
		return s1mtr$projectPointToScreen(wx, wy, wz, out) ? out : null;
	}

	/** 无分配投影重载：写入调用方提供的 out[3]（screenX, screenY, windowDepth）；相机后方返回 false。 */
	public boolean s1mtr$projectPointToScreen(double wx, double wy, double wz, double[] out) {
		final MinecraftClient client = MinecraftClient.getInstance();
		if (!frameReady || client == null || out == null || out.length < 3) {
			return false;
		}
		final int sw = client.getWindow().getScaledWidth();
		final int sh = client.getWindow().getScaledHeight();
		final Vector4f clip = scratchClip;
		clip.set((float) (wx - wireCamX), (float) (wy - wireCamY), (float) (wz - wireCamZ), 1.0f);
		wireViewRotation.transform(clip);
		projectionMatrix.transform(clip);
		if (clip.w <= 1.0e-4f) {
			return false;
		}
		final float invW = 1.0f / clip.w;
		out[0] = ((clip.x * invW) * 0.5 + 0.5) * sw;
		out[1] = (1.0 - ((clip.y * invW) * 0.5 + 0.5)) * sh;
		out[2] = MathHelper.clamp(clip.z * invW * 0.5f + 0.5f, 0.0f, 1.0f);
		return true;
	}

	/**
	 * 把世界线段裁剪到相机近平面（clip.w &gt; eps）：两端都在相机后方返回 false；
	 * 一端在后方时沿世界坐标线性插值求与近平面的交点（clip.w 是世界坐标的仿射函数）。
	 * 供 HUD 2D 线框使用，避免跨越近平面时整条棱被直接丢弃（只剩远端端面框）。
	 *
	 * @param out 输出 2 个世界坐标端点（每条 double[3]），仅返回 true 时写入
	 */
	public boolean s1mtr$clipSegmentNear(double[] a, double[] b, double[][] out) {
		if (!frameReady || a == null || b == null || out == null || out.length < 2) {
			return false;
		}
		final float eps = 1.0e-3f;
		final float wa = clipWOf(a);
		final float wb = clipWOf(b);
		final boolean aFront = wa > eps;
		final boolean bFront = wb > eps;
		if (!aFront && !bFront) {
			return false;
		}
		if (aFront && bFront) {
			s1mtr$writePoint(out, 0, a[0], a[1], a[2]);
			s1mtr$writePoint(out, 1, b[0], b[1], b[2]);
			return true;
		}
		final float t = (eps - wa) / (wb - wa);
		final double mx = a[0] + (b[0] - a[0]) * t;
		final double my = a[1] + (b[1] - a[1]) * t;
		final double mz = a[2] + (b[2] - a[2]) * t;
		if (aFront) {
			s1mtr$writePoint(out, 0, a[0], a[1], a[2]);
			s1mtr$writePoint(out, 1, mx, my, mz);
		} else {
			s1mtr$writePoint(out, 0, mx, my, mz);
			s1mtr$writePoint(out, 1, b[0], b[1], b[2]);
		}
		return true;
	}

	/** 写入裁剪输出端点：复用调用方数组（数组缺失时才分配），避免逐棱分配对象。 */
	private static void s1mtr$writePoint(double[][] out, int index, double x, double y, double z) {
		double[] dst = out[index];
		if (dst == null || dst.length < 3) {
			dst = new double[3];
			out[index] = dst;
		}
		dst[0] = x;
		dst[1] = y;
		dst[2] = z;
	}

	/** 世界点裁剪空间 w（相机前方为正）；供线段近平面裁剪。 */
	private float clipWOf(double[] p) {
		final Vector4f c = scratchAux;
		c.set(
				(float) (p[0] - wireCamX),
				(float) (p[1] - wireCamY),
				(float) (p[2] - wireCamZ),
				1.0f);
		wireViewRotation.transform(c);
		projectionMatrix.transform(c);
		return c.w;
	}

	/**
	 * 屏幕点（缩放窗口坐标 + 窗口深度）是否被地形遮挡。
	 * 深度缓冲是左下原点，屏幕 Y 向下 → 采样行需翻转；与剔除判定同口径（DEPTH_EPS_*）。
	 */
	public boolean s1mtr$screenPointOccluded(double screenX, double screenY, float windowDepth) {
		if (!depthReady || depthBuffer == null) {
			return false; // 深度不可用 → 按可见处理，不误导
		}
		final MinecraftClient client = MinecraftClient.getInstance();
		final double sw = client == null ? 1 : client.getWindow().getScaledWidth();
		final double sh = client == null ? 1 : client.getWindow().getScaledHeight();
		final int px = MathHelper.clamp((int) (screenX / sw * bufWidth), 0, bufWidth - 1);
		final int py = MathHelper.clamp((int) ((1.0 - screenY / sh) * bufHeight), 0, bufHeight - 1);
		final float terrain = depthBuffer.get(py * bufWidth + px);
		if (terrain >= 1.0f) {
			return false; // 天空 → 可见
		}
		return terrain < windowDepth - (DEPTH_EPS_BASE + DEPTH_EPS_REL * windowDepth);
	}

	/** 世界点是否被地形遮挡（3D 线框逐段着色用；投影与采样内联，不分配中间数组）。 */
	public boolean s1mtr$pointOccludedWorld(double wx, double wy, double wz) {
		if (!frameReady || !depthReady || depthBuffer == null) {
			return false;
		}
		final MinecraftClient client = MinecraftClient.getInstance();
		if (client == null) {
			return false;
		}
		final Vector4f clip = scratchClip;
		clip.set((float) (wx - wireCamX), (float) (wy - wireCamY), (float) (wz - wireCamZ), 1.0f);
		wireViewRotation.transform(clip);
		projectionMatrix.transform(clip);
		if (clip.w <= 1.0e-4f) {
			return false;
		}
		final float invW = 1.0f / clip.w;
		final double sw = client.getWindow().getScaledWidth();
		final double sh = client.getWindow().getScaledHeight();
		final double screenX = ((clip.x * invW) * 0.5 + 0.5) * sw;
		final double screenY = (1.0 - ((clip.y * invW) * 0.5 + 0.5)) * sh;
		final float windowDepth = MathHelper.clamp(clip.z * invW * 0.5f + 0.5f, 0.0f, 1.0f);
		final int px = MathHelper.clamp((int) (screenX / sw * bufWidth), 0, bufWidth - 1);
		final int py = MathHelper.clamp((int) ((1.0 - screenY / sh) * bufHeight), 0, bufHeight - 1);
		final float terrain = depthBuffer.get(py * bufWidth + px);
		if (terrain >= 1.0f) {
			return false; // 天空 → 可见
		}
		return terrain < windowDepth - (DEPTH_EPS_BASE + DEPTH_EPS_REL * windowDepth);
	}

	/** 供 F3 显示的深度路径状态：off = 开关未开；fb = 开了但不可用（Sodium/Iris/异常，回落旧射线）；ok = 正常。 */
	public String s1mtr$getStatus() {
		if (!S1mtrConfig.trainCullingEnabled() || !S1mtrConfig.trainCullingHighPerf()) {
			return "off";
		}
		return depthReady ? "ok" : "fb";
	}
}
