package top.s1metro.s1mtr.client.render;

import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.state.property.Property;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.mtr.mapping.mapper.OptimizedRenderer;
import org.mtr.mod.block.BlockEyeCandy;
import org.mtr.mod.client.CustomResourceLoader;
import org.mtr.mod.render.DynamicVehicleModel;
import org.mtr.mod.render.StoredMatrixTransformations;
import org.mtr.mod.resource.ObjectResource;
import top.s1metro.s1mtr.service.ModelGeometryService;
import top.s1metro.s1mtr.service.TrainCullingService;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 装饰物件（MTR 装饰物件 / EyeCandy）的真实模型几何分析缓存。
 * <p>
 * 装饰物件可通过资源包预制体（{@code prefabId} → {@code ObjectResource}）渲染自定义 OBJ / bbmodel，
 * 并可在界面/NBT 中手动设置 translateX/Y/Z、rotateX/Y/Z。旧剔除只用方块中心 + 固定半尺寸估算盒：
 * <ul>
 *   <li>手动设置 Y 偏移后判定盒仍停在方块原处（判定不跟随）；</li>
 *   <li>模型伸出方块外或视角俯视时贴图平面不可见、模型本体可见，估算盒被挡 → 误剔。</li>
 * </ul>
 * 这里直接分析真实渲染顶点（bbmodel 重放材质组 consumer；OBJ 读 {@code ObjModel.rawModel}，
 * 均已烘焙资源变换、分组变换与位置偏移）求局部包围盒，再用与 {@code RenderEyeCandy}
 * 完全一致的 StoredMatrixTransformations 变换出世界 AABB。
 * 结果按方块缓存，仅在模型/偏移/朝向变化或资源重载时重算，正常帧仅一次 Map 查询。
 */
public final class DecorationGeometryCache {

	private static final double[] NONE = new double[0];

	private static final class Entry {
		String modelId;
		ObjectResource resource;
		/** 上次计算时方块实体的手动变换（用于每帧快速比对，不变则零重算）。 */
		float tx, ty, tz, rx, ry, rz;
		/** 上次计算时的方块状态与朝向角度（状态对象未变时跳过属性遍历）。 */
		BlockState blockState;
		float yaw;
		double[] worldBox;
		int lastFrame;
		int lastAttemptFrame = Integer.MIN_VALUE;
	}

	private static final Map<Long, Entry> EYE_CANDY_CACHE = new HashMap<>();
	/** 资源实例 → 模型局部包围盒（WeakHashMap，资源热重载换新实例自动失效）。 */
	private static final Map<ObjectResource, double[]> LOCAL_BOX_CACHE = new WeakHashMap<>();
	private static int lastPruneFrame = Integer.MIN_VALUE;

	private DecorationGeometryCache() {
	}

	/**
	 * 取装饰物件当前模型的世界 AABB（min/max 六元组）；无模型 / 资源未就绪返回 null。
	 * 调用方应回退估算锚点盒。
	 */
	public static double[] s1mtr$getEyeCandyWorldBox(BlockEyeCandy.BlockEntity entity, BlockPos pos, int frameSerial) {
		if (entity == null || pos == null) {
			return null;
		}
		final String modelId = entity.getModelId();
		if (modelId == null || modelId.isEmpty()) {
			return null;
		}
		final float tx = entity.getTranslateX(), ty = entity.getTranslateY(), tz = entity.getTranslateZ();
		final float rx = entity.getRotateX(), ry = entity.getRotateY(), rz = entity.getRotateZ();
		final long key = pos.asLong();
		final BlockState state = s1mtr$getBlockState(pos);

		Entry e = EYE_CANDY_CACHE.get(key);
		if (e == null) {
			e = new Entry();
			EYE_CANDY_CACHE.put(key, e);
		}
		e.lastFrame = frameSerial;
		final boolean samePose = e.tx == tx && e.ty == ty && e.tz == tz
				&& e.rx == rx && e.ry == ry && e.rz == rz;
		final boolean sameState = state == null ? e.blockState == null : state == e.blockState;
		if (modelId.equals(e.modelId) && samePose && sameState) {
			if (e.worldBox != null && e.resource != null) {
				return e.worldBox;
			}
			// 同一模型/姿态刚尝试失败（资源尚未加载）或本帧已试过，限制重试频率
			if (frameSerial - e.lastAttemptFrame < 20 || e.lastAttemptFrame == frameSerial) {
				return null;
			}
		}
		// 每帧每方块最多尝试一次
		if (e.lastAttemptFrame == frameSerial) {
			return null;
		}
		e.lastAttemptFrame = frameSerial;
		e.modelId = modelId;
		e.tx = tx; e.ty = ty; e.tz = tz;
		e.rx = rx; e.ry = ry; e.rz = rz;
		if (!sameState || state != null) {
			e.blockState = state;
			e.yaw = state == null ? 0.0F : s1mtr$facingRotation(state);
		}
		s1mtr$pruneMaybe(frameSerial);

		final ObjectResource resource = s1mtr$findObject(modelId);
		if (resource == null) {
			e.resource = null;
			e.worldBox = null;
			return null;
		}
		e.resource = resource;
		final double[] local = s1mtr$localBox(resource);
		if (local == null) {
			e.worldBox = null;
			return null;
		}
		e.worldBox = s1mtr$computeWorldBox(local, pos, tx, ty, tz, rx, ry, rz, e.yaw);
		return e.worldBox;
	}

	private static BlockState s1mtr$getBlockState(BlockPos pos) {
		try {
			final MinecraftClient client = MinecraftClient.getInstance();
			if (client == null || client.world == null) {
				return null;
			}
			return client.world.getBlockState(pos);
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static ObjectResource s1mtr$findObject(String modelId) {
		final ObjectResource[] holder = new ObjectResource[1];
		try {
			CustomResourceLoader.getObjectById(modelId, r -> holder[0] = r);
		} catch (Throwable ignored) {
		}
		return holder[0];
	}

	/**
	 * 分析模型真实渲染网格顶点求模型局部 AABB（渲染局部系，含资源自身 translation/rotation/scale/mirror、
	 * 分组变换与位置偏移）。由 {@link top.s1metro.s1mtr.service.ModelGeometryService} 在
	 * DynamicVehicleModel 清空材质组/OBJ 表前捕获真实顶点（bbmodel 重放 MaterialGroup consumers、
	 * OBJ 读 rawModel），单位统一为格。仅未启用优化渲染的旧路径回退 PartDetails 盒；
	 * 其余拿不到几何时返回 null（调用方 fail-open，绝不再画/剔单位混用的巨型框）。
	 */
	private static double[] s1mtr$localBox(ObjectResource resource) {
		final double[] cached = LOCAL_BOX_CACHE.get(resource);
		if (cached != null) {
			return cached == NONE ? null : cached;
		}
		final DynamicVehicleModel dvm;
		try {
			dvm = resource.getDynamicVehicleModel();
		} catch (Throwable ignored) {
			return null; // 资源尚未加载/失效：不写缓存，稍后重试
		}
		if (dvm == null) {
			return null;
		}
		try {
			final ModelGeometryService.Geometry geometry = ModelGeometryService.s1mtr$getGeometry(dvm);
			if (geometry != null) {
				if (geometry.bounds != null) {
					final double[] out = geometry.bounds.clone();
					LOCAL_BOX_CACHE.put(resource, out);
					return out;
				}
				LOCAL_BOX_CACHE.put(resource, NONE);
				return null;
			}
			if (!OptimizedRenderer.hasOptimizedRendering()) {
				// 旧渲染路径（未启用 OptimizedRenderer）：退回 MTR PartDetails 部件盒合并
				final List<double[]> boxes = TrainCullingService.s1mtr$collectModelBoxes(dvm.modelProperties);
				final double[] bounds = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
						Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
				boolean has = false;
				for (double[] b : boxes) {
					if (b == null || b.length < 6) {
						continue;
					}
					for (int i = 0; i < 3; i++) {
						bounds[i] = Math.min(bounds[i], b[i]);
						bounds[i + 3] = Math.max(bounds[i + 3], b[i + 3]);
					}
					has = true;
				}
				if (has) {
					LOCAL_BOX_CACHE.put(resource, bounds);
					return bounds;
				}
				LOCAL_BOX_CACHE.put(resource, NONE);
				return null;
			}
		} catch (Throwable ignored) {
		}
		return null; // 捕获尚未就绪：不写缓存，稍后重试
	}

	/** 与 RenderEyeCandy 完全一致的变换链求模型→世界矩阵，再把局部 AABB 8 角变换为世界 AABB。 */
	private static double[] s1mtr$computeWorldBox(double[] local, BlockPos pos,
												  float tx, float ty, float tz,
												  float rx, float ry, float rz, float yaw) {
		final double[] wb = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
				Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
		try {
			final StoredMatrixTransformations st =
					new StoredMatrixTransformations(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
			st.add(g -> {
				g.translate(tx, ty, tz);
				g.rotateYDegrees(180.0F - yaw);
				g.rotateXRadians(rx + (float) Math.PI);
				g.rotateYRadians(ry);
				g.rotateZRadians(rz);
			});
			final Matrix4f matrix = TrainCullingService.s1mtr$getCarWorldMatrix(st);
			if (matrix == null) {
				return null;
			}
			final Vector4f v = new Vector4f();
			for (int i = 0; i < 8; i++) {
				v.set((float) ((i & 1) == 0 ? local[0] : local[3]),
						(float) ((i & 2) == 0 ? local[1] : local[4]),
						(float) ((i & 4) == 0 ? local[2] : local[5]), 1.0F);
				matrix.transform(v);
				if (v.x < wb[0]) wb[0] = v.x;
				if (v.y < wb[1]) wb[1] = v.y;
				if (v.z < wb[2]) wb[2] = v.z;
				if (v.x > wb[3]) wb[3] = v.x;
				if (v.y > wb[4]) wb[4] = v.y;
				if (v.z > wb[5]) wb[5] = v.z;
			}
			// 退化薄片略扩，保证视锥/采样点稳定
			for (int i = 0; i < 3; i++) {
				if (wb[i + 3] - wb[i] < 0.02) {
					wb[i] -= 0.01;
					wb[i + 3] += 0.01;
				}
			}
			return wb;
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static float s1mtr$facingRotation(BlockState state) {
		try {
			for (Property<?> property : state.getProperties()) {
				if ("facing".equals(property.getName())) {
					final Comparable<?> value = state.get(property);
					if (value instanceof Direction d) {
						return d.asRotation();
					}
					break;
				}
			}
		} catch (Throwable ignored) {
		}
		return 0.0F;
	}

	private static void s1mtr$pruneMaybe(int frameSerial) {
		if (frameSerial == lastPruneFrame) {
			return;
		}
		lastPruneFrame = frameSerial;
		if (EYE_CANDY_CACHE.size() <= 128) {
			return;
		}
		final Iterator<Map.Entry<Long, Entry>> it = EYE_CANDY_CACHE.entrySet().iterator();
		while (it.hasNext()) {
			final Entry e = it.next().getValue();
			if (frameSerial - e.lastFrame > 240) {
				it.remove();
			}
		}
	}
}
