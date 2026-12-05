package top.s1metro.s1mtr.mixin.client;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import org.mtr.core.data.Vector;
import org.mtr.core.data.VehicleCar;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mod.client.VehicleRidingMovement;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.RenderVehicles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(RenderVehicles.class)
public abstract class VehicleRenderCullMixin {

	private static final double CULL_DIST_SQ = 25000000.0;
	private static final double FOV_MARGIN_DEG = 5.0;

	@WrapOperation(
			method = "render",
			at = @At(
					value = "INVOKE",
					target = "Lorg/mtr/mod/data/VehicleExtension;getSmoothedVehicleCarsAndPositions(J)Lorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;"
			)
	)
	private static ObjectArrayList<?> s1mtr$cullTrain(
			VehicleExtension vehicle,
			long millisElapsed,
			Operation<ObjectArrayList<?>> original
	) {
		if (!top.s1metro.s1mtr.service.S1mtrConfig.trainCullingEnabled()) {
			return original.call(vehicle, millisElapsed);
		}

		if (VehicleRidingMovement.isRiding(vehicle.getId())) {
			return original.call(vehicle, millisElapsed);
		}

		if (!s1mtr$trainInFrustum(vehicle)) {
			return new ObjectArrayList<>();
		}

		return original.call(vehicle, millisElapsed);
	}

	private static boolean s1mtr$trainInFrustum(VehicleExtension vehicle) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null) {
			return true;
		}

		Camera camera = client.getEntityRenderer().getCamera();
		if (camera == null) {
			return true;
		}

		net.minecraft.util.math.Vec3d camPos = camera.getPos();

		// 列车头部位置（可直接取）
		Vector headPos;
		try {
			headPos = vehicle.getHeadPosition();
		} catch (Exception ignored) {
			headPos = null;
		}

		// 列车尾部位置：取所有车厢位置的最后一个
		Vector tailPos = null;
		try {
			ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
					vehicle.getVehicleCarsAndPositions();
			if (cars != null && !cars.isEmpty()) {
				ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> lastPositions =
						cars.get(cars.size() - 1).getRight();
				if (lastPositions != null && !lastPositions.isEmpty()) {
					tailPos = lastPositions.get(lastPositions.size() - 1).getLeft();
				}
			}
		} catch (Exception ignored) {
		}

		// 头或尾有一个在视锥体内，就不剔除（避免列车突然消失）
		boolean headVisible = headPos != null && s1mtr$pointInFrustum(camera, camPos, headPos);
		boolean tailVisible = tailPos != null && s1mtr$pointInFrustum(camera, camPos, tailPos);

		if (!headVisible && !tailVisible) {
			return false;
		}

		return true;
	}

	private static boolean s1mtr$pointInFrustum(Camera camera, net.minecraft.util.math.Vec3d camPos, Vector point) {
		double dx = point.x() - camPos.x;
		double dy = point.y() - camPos.y;
		double dz = point.z() - camPos.z;
		double distSq = dx * dx + dy * dy + dz * dz;

		if (distSq > CULL_DIST_SQ) {
			return false;
		}

		double len = Math.sqrt(distSq);
		if (len > 0.0) {
			return s1mtr$isInFrustum(camera, dx, dy, dz, len);
		}

		return true;
	}

	private static boolean s1mtr$isInFrustum(Camera camera, double dx, double dy, double dz, double len) {
		float yaw = camera.getYaw();
		float pitch = camera.getPitch();

		double dirX = -Math.sin(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch));
		double dirY = -Math.sin(Math.toRadians(pitch));
		double dirZ = Math.cos(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch));

		double cosAngle = (dirX * dx + dirY * dy + dirZ * dz) / len;

		float fovDeg = camera.getFov();
		double halfFovRad = Math.toRadians((fovDeg + FOV_MARGIN_DEG) * 0.5);
		double frustumCos = Math.cos(halfFovRad);

		return cosAngle >= frustumCos;
	}
}
