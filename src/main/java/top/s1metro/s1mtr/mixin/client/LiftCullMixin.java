package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.mtr.core.data.Lift;
import org.mtr.core.tool.Vector;
import org.mtr.mapping.holder.ClientWorld;
import org.mtr.mapping.holder.Vector3d;
import org.mtr.mapping.holder.World;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.client.VehicleRidingMovement;
import org.mtr.mod.item.ItemLiftRefresher;
import org.mtr.mod.render.PositionAndRotation;
import org.mtr.mod.render.RenderLifts;
import org.mtr.mod.render.WorkerThread;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.client.render.DebugDepthOverlay;
import top.s1metro.s1mtr.service.DepthCullingService;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 电梯轿厢（MTR {@code RenderLifts}）剔除：套用与列车相同的判定管线。
 * <p>
 * MTR 自带的电梯剔除（{@code WorkerThread.scheduleLifts} 里的 {@code OcclusionCullingInstance}）
 * 用一个以电梯位置为中心、边长 2×max(高,宽,深) 的大立方体做粗糙遮挡，且结果晚一帧生效；
 * 这里改为在主线程每帧渲染前用真实轿厢 AABB（宽/深/高 + 裕量）走
 * {@link DepthCullingService#s1mtr$testCarVisible}（与车厢高速路径同一套深度判定），
 * 深度不可用时回落 {@link TrainCullingService#s1mtr$isWorldBoxVisible} 射线判定；
 * 滞回复用 {@link TrainCullingService#s1mtr$shouldCullLift}。默认关闭/深度隐藏模式逻辑与装饰物一致。
 * <p>
 * 乘坐中的电梯永不剔除：MTR 把上/下梯与轿内移动逻辑都写在 {@code shouldRender} 分支里。
 */
@Mixin(RenderLifts.class)
public abstract class LiftCullMixin {

	/** 本帧已算好的电梯世界位姿缓存：供 lambda 内原 getLiftPositionAndRotation 调用复用，避免每帧重复寻路。 */
	private static final Map<Long, PositionAndRotation> s1mtr$POS_CACHE = new HashMap<>();
	private static int s1mtr$posCacheFrame = -1;

	private static boolean s1mtr$active() {
		return S1mtrConfig.trainCullingEnabled() || S1mtrConfig.debugWorldHideMode();
	}

	/** 与 MTR RenderLifts.getLiftPositionAndRotation 完全同口径（位置 + 偏移 + 朝向）。 */
	private static PositionAndRotation s1mtr$liftPos(ClientWorld clientWorld, Lift lift) {
		final Vector position = lift.getPosition((floorPosition1, floorPosition2) ->
				ItemLiftRefresher.findPath(new World(clientWorld.data), floorPosition1, floorPosition2));
		return new PositionAndRotation(
				new Vector(position.x + lift.getOffsetX(), position.y + lift.getOffsetY(), position.z + lift.getOffsetZ()),
				-Math.PI / 2 - lift.getAngle().angleRadians, 0);
	}

	@Inject(method = "render", at = @At("HEAD"))
	private static void s1mtr$cullLifts(long millisElapsed, Vector3d cameraShakeOffset, CallbackInfo ci) {
		if (!s1mtr$active()) {
			return;
		}
		final MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null || client.player == null) {
			return;
		}
		final ClientWorld world = new ClientWorld(client.world);
		final Camera camera = ((GameRendererAccessor) client.gameRenderer).s1mtr$getCamera();
		if (world == null || camera == null) {
			return;
		}
		final Vec3d camPos = camera.getPos();
		final TrainCullingService culling = TrainCullingService.get();
		final int frame = culling.s1mtr$getFrameId();
		if (frame != s1mtr$posCacheFrame) {
			s1mtr$POS_CACHE.clear();
			s1mtr$posCacheFrame = frame;
		}
		final boolean hideMode = S1mtrConfig.debugWorldHideMode();
		final boolean highPerf = S1mtrConfig.trainCullingHighPerf();
		final boolean debug = S1mtrConfig.debugGeometryEnabled();
		final Vector4f tmp = new Vector4f();

		for (MinecraftClientData.LiftWrapper wrapper : MinecraftClientData.getInstance().liftWrapperList.values()) {
			final Lift lift = wrapper.getLift();
			if (lift == null) {
				// 异常兜底：保留渲染，绝不误剔
				wrapper.shouldRender = true;
				continue;
			}
			final PositionAndRotation pr;
			try {
				pr = s1mtr$liftPos(world, lift);
			} catch (Throwable ignored) {
				wrapper.shouldRender = true;
				continue;
			}
			if (pr == null) {
				wrapper.shouldRender = true;
				continue;
			}
			s1mtr$POS_CACHE.put(lift.getId(), pr);

			// 以 Dump2 实测的“完整 MTR 管线在 yaw=0 时相对锚点的输出坐标”为基准：
			// 完整管线 = T(锚点)·Ry(yaw+π)·Rx(π)·T(0,-1.5,0)·模型局部，
			// 其中 Ry(yaw+π)·Rx(π)·T(0,-1.5,0) = Ry(yaw)·[Ry(π)·Rx(π)·T(0,-1.5,0)]，
			// 括号内即 yaw=0 的输出。故盒直接写 post-transform 结果、矩阵只乘 Ry(pr.yaw)。
			// RenderLifts 传入 (round(height*2), round(width), round(depth))；局部 x/z 外轮廓 =
			// (格数/2 - 0.125)（角/边件内缩 2px），门框固定 ±1.0，门扇滑开后外缘 =
			// 0.75 + 12*clamp(doorValue/0.75,0,1) px/16；z 单面 -D/2..D/2-0.125、双面 ±D/2；
			// y 从地板 -1/16 到顶棚 H2/2 + 1/16（baseTransform 的 -1.5 已在实测输出中抵消）。
			final int widthBlocks = Math.max(1, (int) Math.round(lift.getWidth()));
			final int depthBlocks = Math.max(1, (int) Math.round(lift.getDepth()));
			final int heightHalfBlocks = Math.max(4, (int) Math.round(lift.getHeight() * 2));
			final double doorSlide = Math.min(1.0, Math.max(0.0, lift.getDoorValue() / 0.75)) * 12.0 / 16.0;
			final double halfX = Math.max(Math.max(widthBlocks * 0.5 - 0.125, 1.0), 0.75 + doorSlide);
			final double halfZ = depthBlocks * 0.5;
			final double zMax = lift.getIsDoubleSided() ? halfZ : halfZ - 0.125;
			final double yMin = -0.0625;
			final double yMax = heightHalfBlocks * 0.5 + 0.0625;
			final double eps = 0.01;
			final double w = widthBlocks;
			final double d = depthBlocks;
			final double[] box = {-halfX - eps, yMin - eps, -halfZ - eps, halfX + eps, yMax + eps, zMax + eps};
			final float px = (float) pr.position.x;
			final float py = (float) pr.position.y;
			final float pz = (float) pr.position.z;
			final Matrix4f matrix = new Matrix4f()
					.translation(px, py, pz)
					.rotateY((float) pr.yaw);

			final boolean riding = VehicleRidingMovement.isRiding(lift.getId());
			final boolean culled;
			if (riding) {
				// 乘坐中必须保持渲染：MTR 的轿内移动/下梯逻辑在 shouldRender 分支内
				culled = false;
			} else if (hideMode) {
				culled = S1mtrConfig.trainCullingEnabled() || S1mtrConfig.debugWorldHideMode();
			} else {
				boolean visible;
				Boolean depthVisible = null;
				if (highPerf) {
					depthVisible = DepthCullingService.get().s1mtr$testCarVisible(
							client, camPos, pr.position.x, pr.position.y, pr.position.z,
							w, d, null, null, Collections.singletonList(box), matrix);
				}
				if (depthVisible != null) {
					visible = depthVisible;
				} else {
					double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
					double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
					for (int i = 0; i < 8; i++) {
						tmp.set((float) (((i & 1) == 0) ? box[0] : box[3]),
								(float) (((i & 2) == 0) ? box[1] : box[4]),
								(float) (((i & 4) == 0) ? box[2] : box[5]), 1.0f);
						matrix.transform(tmp);
						if (tmp.x < minX) minX = tmp.x;
						if (tmp.y < minY) minY = tmp.y;
						if (tmp.z < minZ) minZ = tmp.z;
						if (tmp.x > maxX) maxX = tmp.x;
						if (tmp.y > maxY) maxY = tmp.y;
						if (tmp.z > maxZ) maxZ = tmp.z;
					}
					visible = culling.s1mtr$isWorldBoxVisible(minX, minY, minZ, maxX, maxY, maxZ);
				}
				culled = culling.s1mtr$shouldCullLift(lift.getId(), visible);
			}
			wrapper.shouldRender = !culled;

			if (debug) {
				// 每部电梯必须使用独立的角点数组：DebugBox 保存的是引用，
				// 复用同一个数组会让所有电梯的调试盒都指向最后一部电梯的位置（多部电梯的框叠成一个）
				final double[][] corners = new double[8][3];
				for (int i = 0; i < 8; i++) {
					tmp.set((float) (((i & 1) == 0) ? box[0] : box[3]),
							(float) (((i & 2) == 0) ? box[1] : box[4]),
							(float) (((i & 4) == 0) ? box[2] : box[5]), 1.0f);
					matrix.transform(tmp);
					corners[i][0] = tmp.x;
					corners[i][1] = tmp.y;
					corners[i][2] = tmp.z;
				}
				culling.s1mtr$addDebugBox(corners,
						"lift " + DebugDepthOverlay.shortVehicleId(lift.getId()), culled, false);
			}
		}
	}

	/**
	 * 我们的剔除接管时，跳过 MTR 自带的立方体遮挡任务（避免重复计算与晚一帧的旧结果回写）；
	 * 未开启时保持原样。
	 */
	@Redirect(
			method = "render",
			at = @At(value = "INVOKE", target = "Lorg/mtr/mod/render/WorkerThread;scheduleLifts(Ljava/util/function/Consumer;)V")
	)
	private static void s1mtr$skipMtrLiftCulling(WorkerThread worker, Consumer<?> task) {
		if (s1mtr$active()) {
			return;
		}
		//noinspection unchecked
		worker.scheduleLifts((Consumer) task);
	}

	/**
	 * 复用 HEAD 中算好的位姿，避免每帧每条电梯再做一次 lift track 寻路。
	 */
	@Redirect(
			method = "lambda$render$6",
			at = @At(value = "INVOKE", target = "Lorg/mtr/mod/render/RenderLifts;getLiftPositionAndRotation(Lorg/mtr/mapping/holder/ClientWorld;Lorg/mtr/core/data/Lift;)Lorg/mtr/mod/render/PositionAndRotation;")
	)
	private static PositionAndRotation s1mtr$reuseLiftPos(ClientWorld clientWorld, Lift lift) {
		final PositionAndRotation cached = s1mtr$POS_CACHE.get(lift.getId());
		if (cached != null && s1mtr$posCacheFrame == TrainCullingService.get().s1mtr$getFrameId()) {
			return cached;
		}
		return s1mtr$liftPos(clientWorld, lift);
	}
}
