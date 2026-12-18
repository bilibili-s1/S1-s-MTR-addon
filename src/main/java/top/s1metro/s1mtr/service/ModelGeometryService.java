package top.s1metro.s1mtr.service;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.mapping.mapper.OptimizedModel;
import org.mtr.mapping.render.batch.MaterialProperties;
import org.mtr.mapping.render.model.RawMesh;
import org.mtr.mapping.render.model.RawModel;
import org.mtr.mapping.render.vertex.CapturingVertexConsumer;
import org.mtr.mapping.render.vertex.Vertex;
import org.mtr.mod.render.DynamicVehicleModel;
import org.mtr.mod.resource.OptimizedModelWrapper;
import top.s1metro.s1mtr.mixin.client.DynamicVehicleModelAccessor;
import top.s1metro.s1mtr.mixin.client.MaterialGroupAccessor;
import top.s1metro.s1mtr.mixin.client.MaterialGroupWrapperAccessor;
import top.s1metro.s1mtr.mixin.client.ObjModelAccessor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * 从 MTR 真实渲染网格捕获 {@link DynamicVehicleModel} 的模型局部坐标几何包围盒。
 * <p>
 * MTR 的 {@code ModelPropertiesPart.writeCache} 会在 {@code writeFloorsAndDoorways} 末尾清空
 * 模型自身的材质组/OBJ 表，因此必须在清空前（{@code DynamicVehicleModelGeometryMixin} 注入 HEAD）
 * 捕获真实渲染顶点：
 * <ul>
 *   <li>bbmodel：重放每个 {@code MaterialGroup} 的 {@code modelPartConsumers}
 *       （{@code ModelPart.render} → {@link CapturingVertexConsumer}），顶点已包含 Blockbench
 *       分组 origin/旋转链、元素旋转、modelYOffset、addCube 位置平移与 flipped 180° 旋转；</li>
 *   <li>OBJ：遍历 {@code ObjModel.rawModel}（{@code addTransformation} 追加后的最终顶点，
 *       已含 ObjectResource 的 translation/rotation/scale/mirror 与每个位置偏移），单位为格。</li>
 * </ul>
 * 结果按 DVM 实例弱键缓存；每条 consumer 的顶点 AABB 作为独立部件盒（供车厢逐部件遮挡判定
 * 与调试轮廓），全部顶点并集作为模型整体局部包围盒（供装饰物件世界 AABB）。
 */
public final class ModelGeometryService {

	/** 模型局部坐标下的几何结果（只读）。boxes 每条为一个 consumer 顶点的 AABB，bounds 为整体并集。 */
	public static final class Geometry {
		public final List<double[]> boxes;
		public final double[] bounds;

		private Geometry(List<double[]> boxes, double[] bounds) {
			this.boxes = boxes;
			this.bounds = bounds;
		}
	}

	private static final Map<DynamicVehicleModel, Geometry> CACHE = new WeakHashMap<>();

	private ModelGeometryService() {
	}

	/**
	 * 取 DVM 的真实几何（缓存命中直接返回；未捕获时尝试从当前仍保留的表捕获）。不可用返回 null。
	 * 返回值非 null 即表示模型几何已就绪（boxes 可能为空表示无渲染几何）。
	 */
	public static Geometry s1mtr$getGeometry(DynamicVehicleModel dvm) {
		if (dvm == null) {
			return null;
		}
		synchronized (CACHE) {
			final Geometry cached = CACHE.get(dvm);
			if (cached != null) {
				return cached;
			}
		}
		final Geometry computed = s1mtr$compute(dvm);
		if (computed != null) {
			synchronized (CACHE) {
				final Geometry existing = CACHE.get(dvm);
				if (existing != null) {
					return existing;
				}
				CACHE.put(dvm, computed);
			}
		}
		return computed;
	}

	/** 在 {@code DynamicVehicleModel.writeFloorsAndDoorways} HEAD（清空模型表之前）调用。 */
	public static void s1mtr$captureFromDvm(DynamicVehicleModel dvm) {
		if (dvm == null) {
			return;
		}
		synchronized (CACHE) {
			if (CACHE.containsKey(dvm)) {
				return;
			}
		}
		final Geometry computed = s1mtr$compute(dvm);
		if (computed != null) {
			synchronized (CACHE) {
				CACHE.putIfAbsent(dvm, computed);
			}
		}
	}

	private static Geometry s1mtr$compute(DynamicVehicleModel dvm) {
		final List<double[]> boxes = new ArrayList<>();
		final double[] bounds = newBounds();
		boolean ready = false;
		try {
			ready |= s1mtr$captureMaterialGroups(dvm, boxes, bounds);
		} catch (Throwable ignored) {
		}
		try {
			ready |= s1mtr$captureObjModels(dvm, boxes, bounds);
		} catch (Throwable ignored) {
		}
		if (!ready) {
			return null;
		}
		final double[] boundsOut = bounds[0] <= bounds[3] ? bounds : null;
		return new Geometry(Collections.unmodifiableList(boxes), boundsOut);
	}

	/**
	 * 捕获 bbmodel 材质组：重放每个 consumer 进 {@link CapturingVertexConsumer}，
	 * 每段新增顶点求 AABB。每个 MaterialGroup 复用一个 CapturingVertexConsumer。
	 */
	private static boolean s1mtr$captureMaterialGroups(DynamicVehicleModel dvm, List<double[]> boxes, double[] bounds) {
		final Object2ObjectOpenHashMap<?, ?> map = ((DynamicVehicleModelAccessor) (Object) dvm).s1mtr$getMaterialGroupsDoorsClosed();
		if (map == null || map.isEmpty()) {
			return false;
		}
		boolean sawGroup = false;
		for (Object stageMapObj : map.values()) {
			if (!(stageMapObj instanceof Map<?, ?> stageMap)) {
				continue;
			}
			for (Object wrapperObj : stageMap.values()) {
				if (!(wrapperObj instanceof OptimizedModelWrapper.MaterialGroupWrapper wrapper)) {
					continue;
				}
				final OptimizedModel.MaterialGroup materialGroup;
				try {
					materialGroup = ((MaterialGroupWrapperAccessor) (Object) wrapper).s1mtr$getMaterialGroup();
				} catch (Throwable ignored) {
					continue;
				}
				if (materialGroup == null) {
					continue; // 未启用优化渲染时 wrapper 内为 null，交给旧部件盒兜底
				}
				sawGroup = true;
				final MaterialProperties materialProperties = ((MaterialGroupAccessor) (Object) materialGroup).s1mtr$getMaterialProperties();
				final List<Consumer<CapturingVertexConsumer>> consumers = ((MaterialGroupAccessor) (Object) materialGroup).s1mtr$getModelPartConsumers();
				if (materialProperties == null || consumers == null || consumers.isEmpty()) {
					continue;
				}
				final CapturingVertexConsumer capturing = new CapturingVertexConsumer();
				capturing.beginStage(materialProperties);
				final RawMesh mesh = capturing.rawModel.getRawMesh(materialProperties);
				if (mesh == null || mesh.vertices == null) {
					continue;
				}
				for (Consumer<CapturingVertexConsumer> consumer : consumers) {
					if (consumer == null) {
						continue;
					}
					final int start = mesh.vertices.size();
					try {
						consumer.accept(capturing);
					} catch (Throwable ignored) {
					}
					final int end = mesh.vertices.size();
					if (end > start) {
						s1mtr$accBox(mesh.vertices, start, end, boxes, bounds);
					}
				}
			}
		}
		return sawGroup;
	}

	/** 捕获 OBJ：每个 ObjModelWrapper 的 rawModel 已含位置化后的最终顶点，合并为一个部件盒。 */
	private static boolean s1mtr$captureObjModels(DynamicVehicleModel dvm, List<double[]> boxes, double[] bounds) {
		final Object2ObjectOpenHashMap<?, ?> map = ((DynamicVehicleModelAccessor) (Object) dvm).s1mtr$getObjModelsDoorsClosed();
		if (map == null || map.isEmpty()) {
			return false;
		}
		boolean sawObj = false;
		final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Object stageMapObj : map.values()) {
			if (!(stageMapObj instanceof Map<?, ?> stageMap)) {
				continue;
			}
			for (Object listObj : stageMap.values()) {
				if (!(listObj instanceof List<?> list)) {
					continue;
				}
				for (Object item : list) {
					if (!(item instanceof OptimizedModelWrapper.ObjModelWrapper wrapper) || wrapper.objModel == null) {
						continue;
					}
					sawObj = true;
					if (!seen.add(wrapper.objModel)) {
						continue;
					}
					final RawModel raw = ((ObjModelAccessor) (Object) wrapper.objModel).s1mtr$getRawModel();
					if (raw == null) {
						continue;
					}
					final double[] box = newBounds();
					final boolean[] found = {false};
					raw.iterateRawMeshList(mesh -> {
						if (mesh == null || mesh.vertices == null) {
							return;
						}
						for (int i = 0; i < mesh.vertices.size(); i++) {
							final Vertex v = mesh.vertices.get(i);
							if (v == null || v.position == null) {
								continue;
							}
							final double x = v.position.getX();
							final double y = v.position.getY();
							final double z = v.position.getZ();
							if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
								continue;
							}
							if (x < box[0]) box[0] = x;
							if (y < box[1]) box[1] = y;
							if (z < box[2]) box[2] = z;
							if (x > box[3]) box[3] = x;
							if (y > box[4]) box[4] = y;
							if (z > box[5]) box[5] = z;
							found[0] = true;
						}
					});
					if (found[0]) {
						s1mtr$addBox(box, boxes, bounds);
					}
				}
			}
		}
		return sawObj;
	}

	private static void s1mtr$accBox(List<Vertex> vertices, int start, int end, List<double[]> boxes, double[] bounds) {
		final double[] box = newBounds();
		for (int i = start; i < end; i++) {
			final Vertex v = vertices.get(i);
			if (v == null || v.position == null) {
				continue;
			}
			final double x = v.position.getX();
			final double y = v.position.getY();
			final double z = v.position.getZ();
			if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
				continue;
			}
			if (x < box[0]) box[0] = x;
			if (y < box[1]) box[1] = y;
			if (z < box[2]) box[2] = z;
			if (x > box[3]) box[3] = x;
			if (y > box[4]) box[4] = y;
			if (z > box[5]) box[5] = z;
		}
		if (box[0] <= box[3] && box[1] <= box[4] && box[2] <= box[5]) {
			s1mtr$addBox(box, boxes, bounds);
		}
	}

	private static void s1mtr$addBox(double[] box, List<double[]> boxes, double[] bounds) {
		// 异常巨大的顶点（损坏模型）不参与判定，避免单个坏顶点污染整车盒
		if ((box[3] - box[0]) > 500.0 || (box[4] - box[1]) > 500.0 || (box[5] - box[2]) > 500.0) {
			return;
		}
		for (int i = 0; i < 3; i++) {
			if (box[i] < bounds[i]) bounds[i] = box[i];
			if (box[i + 3] > bounds[i + 3]) bounds[i + 3] = box[i + 3];
		}
		// 退化薄片扩 0.01，保证 slab 求交稳定
		if (box[3] - box[0] < 0.01) { box[0] -= 0.01; box[3] += 0.01; }
		if (box[4] - box[1] < 0.01) { box[1] -= 0.01; box[4] += 0.01; }
		if (box[5] - box[2] < 0.01) { box[2] -= 0.01; box[5] += 0.01; }
		boxes.add(box);
	}

	private static double[] newBounds() {
		return new double[]{
				Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
				Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY
		};
	}
}
