package top.s1metro.s1mtr.mixin.client;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import org.mtr.mod.render.DynamicVehicleModel;
import org.mtr.mod.render.StoredMatrixTransformations;
import org.mtr.mod.resource.ModelProperties;
import org.mtr.mod.resource.ModelPropertiesPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Consumer;

@Mixin(DynamicVehicleModel.class)
public abstract class DynamicVehicleModelCullMixin {

	private static final double CULL_DIST_SQ = 25000000.0;
	private static final double FOV_MARGIN_DEG = 5.0;

	@WrapOperation(
			method = "render",
			at = @At(
					value = "INVOKE",
					target = "Lorg/mtr/mod/resource/ModelProperties;iterateParts(Ljava/util/function/Consumer;)V"
			)
	)
	private void s1mtr$wrapIterateParts(
			ModelProperties modelProperties,
			Consumer<ModelPropertiesPart> consumer,
			Operation<Void> original,
			StoredMatrixTransformations storedMatrixTransformations
	) {
		if (!top.s1metro.s1mtr.service.S1mtrConfig.trainCullingEnabled()) {
			original.call(modelProperties, consumer);
			return;
		}

		if (!storedMatrixTransformations.useDefaultOffset) {
			original.call(modelProperties, consumer);
			return;
		}

		if (!s1mtr$isInFrustum(
				storedMatrixTransformations.initialTranslateX,
				storedMatrixTransformations.initialTranslateY,
				storedMatrixTransformations.initialTranslateZ
		)) {
			return;
		}

		original.call(modelProperties, consumer);
	}

	private static boolean s1mtr$isInFrustum(double x, double y, double z) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null) {
			return true;
		}

		Camera camera = client.getEntityRenderer().getCamera();
		if (camera == null) {
			return true;
		}

		net.minecraft.util.math.Vec3d camPos = camera.getPos();

		double dx = x - camPos.x;
		double dy = y - camPos.y;
		double dz = z - camPos.z;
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
