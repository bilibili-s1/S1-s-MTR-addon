package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mapping.holder.Vector3d;
import org.mtr.mod.client.VehicleRidingMovement;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.RenderVehicles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

@Mixin(RenderVehicles.class)
public abstract class VehicleRenderCullMixin {

	private static final double CULL_DIST_SQ = 25000000.0;
	/** 70° FOV 的半角余弦 (cos 35°)，Minecraft 默认视场角。 */
	private static final double FRUSTUM_COS = Math.cos(Math.toRadians(35.0));

	@Inject(method = "render(JLorg/mtr/mapping/holder/Vector3d;)V", at = @At("HEAD"))
	private static void s1mtr$clearCullCache(long millisElapsed, Vector3d camPos, CallbackInfo ci) {
		TrainCullingService.get().clear();
	}

	private static boolean s1mtr$trainInFrustum(VehicleExtension vehicle) {
		net.minecraft.client.MinecraftClient client = net.minecraft.client.MinecraftClient.getInstance();
		if (client == null) {
			return true;
		}

		Camera camera = ((GameRendererAccessor) client.gameRenderer).s1mtr$getCamera();
		if (camera == null) {
			return true;
		}

		Vec3d camPos = camera.getPos();

		Vector headPos;
		try {
			headPos = vehicle.getHeadPosition();
		} catch (Exception ignored) {
			headPos = null;
		}

		Vector tailPos = null;
		try {
			ObjectArrayList<ObjectObjectImmutablePair<org.mtr.core.data.VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
					vehicle.getVehicleCarsAndPositions();
			if (cars != null && !cars.isEmpty()) {
				ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> lastPositions =
						cars.get(cars.size() - 1).right();
				if (lastPositions != null && !lastPositions.isEmpty()) {
					tailPos = lastPositions.get(lastPositions.size() - 1).left();
				}
			}
		} catch (Exception ignored) {
		}

		boolean headVisible = headPos != null && s1mtr$pointInFrustum(camera, camPos, headPos);
		boolean tailVisible = tailPos != null && s1mtr$pointInFrustum(camera, camPos, tailPos);

		return headVisible || tailVisible;
	}

	private static boolean s1mtr$pointInFrustum(Camera camera, Vec3d camPos, Vector point) {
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

		return cosAngle >= FRUSTUM_COS;
	}
}
