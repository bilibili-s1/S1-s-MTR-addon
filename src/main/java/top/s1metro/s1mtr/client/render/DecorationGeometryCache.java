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
import org.mtr.mod.resource.StoredModelResourceBase;
import top.s1metro.s1mtr.mixin.client.StoredMatrixTransformationsAccessor;
import top.s1metro.s1mtr.service.ModelGeometryService;
import top.s1metro.s1mtr.service.TextureWireframeService;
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
	private static final Map<Object, double[]> LOCAL_BOX_CACHE = new WeakHashMap<>();
	/**
	 * 从真实渲染学到的模型世界 AABB（方块 key → 盒）。
	 * <p>
	 * 附属模组的方块常自带渲染器（如 MSD 的 {@code RenderCatenaryModel}），方块实体上没有任何
	 * 能取到模型 id 的接口，只能在其渲染真正发生时（{@code StoredModelResourceBase.render}）
	 * 用锚点归属回方块，记下"这个方块实际画出来的模型世界范围"。下一帧起就用它判定/画框，
	 * 模型伸出方块外时不会被方块被挡而整件剔除；还没学到之前一律 fail-open。
	 */
	private static final Map<Long, LearnedBox> LEARNED_BOXES = new HashMap<>();
	/** 单侧最大尺寸（格）：正常的装饰预制体远小于此，超过视为单位/数据异常。 */
	private static final double MAX_BOX_SIZE = 24.0;
	/** 盒中心距方块锚点的最大水平/垂直距离（格），防止把邻近列车的模型误记到装饰上。 */
	private static final double MAX_ANCHOR_DIST = 12.0;
	/** 同一方块的真实模型盒重算间隔（帧）。装饰模型是静态的，姿态变化由方块状态/界面触发。 */
	private static final int LEARN_INTERVAL_FRAMES = 30;
	private static int lastLearnedPruneFrame = Integer.MIN_VALUE;

	private static final class LearnedBox {
		double[] box;
		int lastFrame;
		int lastComputeFrame = Integer.MIN_VALUE;
	}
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
			return s1mtr$transformBox(local, matrix);
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** 局部 AABB 8 角经矩阵变换为世界 AABB；退化薄片略扩，保证视锥/采样点稳定。 */
	private static double[] s1mtr$transformBox(double[] local, Matrix4f matrix) {
		final double[] wb = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
				Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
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
		for (int i = 0; i < 3; i++) {
			if (wb[i + 3] - wb[i] < 0.02) {
				wb[i] -= 0.01;
				wb[i + 3] += 0.01;
			}
		}
		return wb;
	}

	/* ===== 从真实渲染学习的模型世界盒（覆盖任何附属模组预制体模型） ===== */

	/**
	 * {@code StoredModelResourceBase.render}（MTR 装饰物件 / 附属模组预制体的统一渲染入口）入口调用：
	 * 把本次渲染所用 {@link StoredMatrixTransformations} 与模型局部 AABB 求成世界 AABB，
	 * 按变换锚点归属到对应装饰方块，供下一帧起作为该方块的真实判定盒。
	 * <p>
	 * 只在锚点能精确对上某个已登记装饰方块时记录（车辆资源不实现该接口，不会混入）；
	 * 盒尺寸/离锚点距离异常（单位错误、串了邻居）时丢弃。
	 */
	public static void s1mtr$recordRenderedModel(StoredModelResourceBase resource, StoredMatrixTransformations st) {
		if (resource == null || st == null) {
			return;
		}
		try {
			final StoredMatrixTransformationsAccessor acc = (StoredMatrixTransformationsAccessor) (Object) st;
			if (!acc.s1mtr$useDefaultOffset()) {
				return;
			}
			final double ax = acc.s1mtr$getInitialTranslateX();
			final double ay = acc.s1mtr$getInitialTranslateY();
			final double az = acc.s1mtr$getInitialTranslateZ();
			final long key = s1mtr$resolveBlockKey(ax, ay, az);
			if (key == TextureWireframeService.NO_TARGET) {
				return;
			}
			final int frame = top.s1metro.s1mtr.service.DepthCullingService.get().s1mtr$frameSerial();
			LearnedBox entry = LEARNED_BOXES.get(key);
			if (entry == null) {
				entry = new LearnedBox();
				LEARNED_BOXES.put(key, entry);
			}
			entry.lastFrame = frame;
			if (entry.lastComputeFrame != Integer.MIN_VALUE
					&& frame - entry.lastComputeFrame < LEARN_INTERVAL_FRAMES) {
				return;
			}
			entry.lastComputeFrame = frame;
			s1mtr$pruneLearned(frame);
			final double[] local = s1mtr$localBoxFor(resource);
			if (local == null) {
				return; // 几何尚未就绪：保留上一次学到的盒（若有），没有就继续 fail-open
			}
			final Matrix4f matrix = TrainCullingService.s1mtr$getCarWorldMatrix(st);
			if (matrix == null) {
				return;
			}
			final double[] sane = s1mtr$sanitizeBox(s1mtr$transformBox(local, matrix), ax, ay, az);
			if (sane != null) {
				entry.box = sane;
			}
		} catch (Throwable ignored) {
		}
	}

	/**
	 * 由渲染变换锚点反查所属装饰方块。MTR 装饰锚点水平方向正好是方块中心（{@code +0.5}），
	 * 垂直方向可能因 yOffset/支架高度上抬，因此按 y, y-1, y-2, y-3 逐格查找（O(1) 次 Map 查询，
	 * 不能遍历全部目标：每个装饰模型每帧都会走这里）。
	 */
	private static long s1mtr$resolveBlockKey(double ax, double ay, double az) {
		final int px = (int) Math.floor(ax);
		final int py = (int) Math.floor(ay);
		final int pz = (int) Math.floor(az);
		for (int dy = 0; dy <= 3; dy++) {
			final long key = TrainCullingService.s1mtr$packBlockPos(px, py - dy, pz);
			if (TextureWireframeService.s1mtr$hasTarget(key)) {
				return key;
			}
		}
		return TextureWireframeService.NO_TARGET;
	}

	/** 取某装饰方块从真实渲染学到的模型世界 AABB；未学到/已过期返回 null（调用方 fail-open）。 */
	public static double[] s1mtr$getLearnedWorldBox(long key) {		final LearnedBox entry = LEARNED_BOXES.get(key);
		if (entry == null) {
			return null;
		}
		final int frame = top.s1metro.s1mtr.service.DepthCullingService.get().s1mtr$frameSerial();
		// 长时间没有再次渲染（被剔除/卸载）：丢弃，下次渲染重新学习
		if (frame - entry.lastFrame > 600) {
			LEARNED_BOXES.remove(key);
			return null;
		}
		return entry.box;
	}

	private static void s1mtr$pruneLearned(int frame) {
		if (frame == lastLearnedPruneFrame) {
			return;
		}
		lastLearnedPruneFrame = frame;
		if (LEARNED_BOXES.size() <= 256) {
			return;
		}
		LEARNED_BOXES.values().removeIf(e -> frame - e.lastFrame > 1200);
	}

	/**
	 * 判定盒合理性过滤：非有限值、负尺寸、近乎零尺寸（点/线）、单侧超过 {@link #MAX_BOX_SIZE}
	 * 格、或离方块锚点过远（串了别的物件）的盒一律视为无效——既不参与剔除也不画线框。
	 * 这能消除退化/异常盒在屏幕上留下的"多余判定线"，也避免巨大盒把整件装饰错判为遮挡。
	 *
	 * @return 合法时返回原盒，否则 null
	 */
	public static double[] s1mtr$sanitizeBox(double[] box, double anchorX, double anchorY, double anchorZ) {
		if (box == null || box.length < 6) {
			return null;
		}
		for (double v : box) {
			if (!Double.isFinite(v)) {
				return null;
			}
		}
		final double dx = box[3] - box[0];
		final double dy = box[4] - box[1];
		final double dz = box[5] - box[2];
		if (dx < 0.0 || dy < 0.0 || dz < 0.0) {
			return null;
		}
		if (dx < 0.02 && dy < 0.02 && dz < 0.02) {
			return null;
		}
		if (dx > MAX_BOX_SIZE || dy > MAX_BOX_SIZE || dz > MAX_BOX_SIZE) {
			return null;
		}
		if (anchorX < box[0] - MAX_ANCHOR_DIST || anchorX > box[3] + MAX_ANCHOR_DIST
				|| anchorY < box[1] - MAX_ANCHOR_DIST || anchorY > box[4] + MAX_ANCHOR_DIST
				|| anchorZ < box[2] - MAX_ANCHOR_DIST || anchorZ > box[5] + MAX_ANCHOR_DIST) {
			return null;
		}
		return box;
	}

	/** 模型局部包围盒（任意 MTR 预制体资源）。 */
	private static double[] s1mtr$localBoxFor(StoredModelResourceBase resource) {
		final double[] cached = LOCAL_BOX_CACHE.get(resource);
		if (cached != null) {
			return cached == NONE ? null : cached;
		}
		if (resource instanceof ObjectResource objectResource) {
			return s1mtr$localBox(objectResource);
		}
		final DynamicVehicleModel dvm;
		try {
			dvm = resource.getDynamicVehicleModel();
		} catch (Throwable ignored) {
			return null;
		}
		if (dvm == null) {
			return null;
		}
		final ModelGeometryService.Geometry geometry = ModelGeometryService.s1mtr$getGeometry(dvm);
		if (geometry == null || geometry.bounds == null) {
			return null;
		}
		final double[] out = geometry.bounds.clone();
		LOCAL_BOX_CACHE.put(resource, out);
		return out;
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
