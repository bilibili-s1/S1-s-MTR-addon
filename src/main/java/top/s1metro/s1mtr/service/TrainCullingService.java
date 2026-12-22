package top.s1metro.s1mtr.service;

import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.Perspective;
import net.minecraft.client.render.Camera;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.render.Frustum;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.BakedQuad;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteContents;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.Util;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import org.mtr.core.data.VehicleCar;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.ints.IntObjectImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mapping.holder.Vector3d;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mapping.mapper.OptimizedRenderer;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.client.VehicleRidingMovement;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.DynamicVehicleModel;
import org.mtr.mod.render.StoredMatrixTransformations;
import org.mtr.mod.resource.ModelPropertiesPart;
import org.mtr.mod.resource.VehicleModel;
import org.mtr.mod.resource.VehicleResource;
import top.s1metro.s1mtr.mixin.client.GraphicsHolderAccessor;
import top.s1metro.s1mtr.mixin.client.ModelPropertiesAccessor;
import top.s1metro.s1mtr.mixin.client.ModelPropertiesPartAccessor;
import top.s1metro.s1mtr.mixin.client.PartDetailsAccessor;
import top.s1metro.s1mtr.mixin.client.VehicleModelAccessor;
import top.s1metro.s1mtr.mixin.client.VehicleResourceAccessor;

import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 基于 MTR 内部位置计算算法的列车遮挡服务。
 * <p>
 * 射线起点为计算原点：车厢中心世界坐标向上偏移 2 个方块。
 * 按精度档位（1-4）生成检查点，对每个检查点做视锥体检查 + 朝摄像机的射线遮挡采样，
 * 任一检查点可见则该车厢可见，否则剔除。
 * <p>
 * 档位定义：
 * <ul>
 *   <li>1档：渲染锚点向上2格（计算原点）朝摄像机发射一根射线</li>
 *   <li>2档：在计算原点高度平面上，额外检查头部和尾部 bogie 的水平位置</li>
 *   <li>3档：头尾端面各4个角点（横向±1.25格，高度 cy+1.5 / cy-1.0），共8个角点；端面中轴点沿用2档</li>
 *   <li>长度基准：检查点总长按车长减 0.5 格，两端各向内 0.25 格</li>
 *   <li>4档：在3档基础上，沿车长的纵向中轴截面放4个点（车长 ±halfLen/3、高度 ±0.5，取中间1/3段，呈2×2），防止墙中间挖洞时整节不渲染</li>
 * </ul>
 */
public final class TrainCullingService {

	private static final double CULL_DIST_SQ = 25000000.0;
	/**
	 * 判定盒冗余（格）：附属模组的"不完整方块"（模型只占方块一部分、或伸出方块外）判定盒
	 * 贴合真实几何后，方块边界误差 + 低分深度像素误差会让盒边缘被判成"被挡"，
	 * 整件装饰直接消失。统一按距离外扩一点冗余，用于视锥与"中心点可见"的廉价快判；
	 * 最终是否剔除一律用未外扩的真实盒到屏幕上逐像素核对。
	 * 基础值 0.15 格，随距离线性增加（远处低分深度空间分辨率更粗），上限 0.6 格。
	 */
	private static final double BOX_PADDING_BASE = 0.15;
	private static final double BOX_PADDING_PER_BLOCK = 0.002;
	private static final double BOX_PADDING_MAX = 0.6;
	/** 单条射线最大采样步数；步长会按射线长度自动放大，避免远距离射线吃掉整帧。 */
	private static final int MAX_RAY_STEPS = 96;
	/** DDA 遍历单条射线最多访问的方块数；超过视为可见（fail-open），防极端距离吃满帧预算。 */
	private static final int MAX_RAY_BLOCKS = 1024;
	/** 默认视锥半角（对应 Minecraft 默认 FOV 70°），仅在读取客户端 FOV 失败时使用。 */
	private static final double DEFAULT_HALF_FOV_DEG = 35.0;
	/** 视锥判定的固定安全裕量（度），覆盖动态 FOV（速度/寒风效果）与视角抖动。 */
	private static final double FRUSTUM_MARGIN_DEG = 6.0;
	/** 视锥半角上限，避免贴近车厢时角半径裕量把阈值推过 90°。 */
	private static final double MAX_HALF_FOV_DEG = 89.0;
	private static final double DEFAULT_HEIGHT = 3.0;
	/** 车厢宽度兜底值（MTR 未提供宽度时使用）。 */
	private static final double DEFAULT_WIDTH = 2.8;
	/** 3档角点横向偏移：从中轴往车厢两侧各扩 1.25 格（原 1.5，向中轴靠拢 0.25）。 */
	private static final double CORNER_LATERAL = 1.25;
	/** 3档角点上层高度：渲染锚点 +1.5 格（原 +2.5，下移 1 格）。 */
	private static final double CORNER_UPPER_Y = 1.5;
	/** 3档角点下层高度：渲染锚点 -1.0 格（原 -0.5，向下 0.5）。 */
	private static final double CORNER_LOWER_Y = -1.0;
	/** 检查点计算时车厢长度的缩短量：总长减 0.5 格（两端各内收 0.25）。 */
	private static final double CAR_LENGTH_INSET = 0.5;
	/** 轨道段角点距中轴的横向距离：轨道两端各向两侧扩 1.25 格。 */
	private static final double RAIL_CORNER_LATERAL = 1.25;

	/**
	 * 轨道段检查点相对轨道定义高度的抬升量（格）。
	 * 轨道常嵌在站台凹槽/道床内，检查点若取轨道自身高度会落在凹槽侧壁或道床石砖内部，
	 * 浅角射线擦进周边不透明方块导致空旷场景下的假性剔除（视觉表现为轨道段无故消失）。
	 * 抬升后检查点位于可见的轨道模型上方，射线从真实可见位置出发。
	 */
	private static final double RAIL_POINT_LIFT = 0.5;
	/**
	 * 轨道段判定盒的模型高度余量：轨道不是一张平面，道砟、桥面、侧线高架/接触网结构都有实体高度。
	 * 判定与调试框统一使用这组余量，保证"框 = 判定范围"，不向上/向下扩就会把高模型误判为薄片。
	 */
	public static final double RAIL_BOX_UP = 1.5;
	public static final double RAIL_BOX_DOWN = 2.0;
	public static final double RAIL_BOX_SIDE = 0.75;

	/**
	 * 静态遮挡剔除滞回：连续遮挡达到此时长才隐藏（毫秒）。
	 * 用于滤除极短的判定抖动；恢复渲染不设延迟（即时显示，避免"出现滞后"的视觉瑕疵），
	 * 根因（射线擦边假遮挡 / 远距离步长漏判）由 DDA 精确遍历与检查点抬高解决。
	 */
	private static final long OCCLUSION_HIDE_MS = 250;

	/** 静态遮挡剔除滞回：已隐藏的物件恢复渲染的延迟（毫秒），0 = 即时恢复。 */
	private static final long OCCLUSION_SHOW_MS = 0;

	/** 全遮挡后延迟剔除的帧数，避免检查点在孔洞间快速移动导致列车闪现（仅列车路径使用）。 */
	private static final int OCCLUSION_DELAY_TICKS = 5;

	/** 调试射线采样步长（方块）。 */
	private static final double RAY_STEP = 0.5;

	/** 当前帧正在被渲染的列车，供 /getcarpos 查询。 */
	private final Map<Long, VehicleExtension> renderedVehicles = new HashMap<>();

	/** 车厢遮挡状态（key = vehicleId*65536+carNumber，value = [连续全遮挡帧数, 最后更新帧号]）。 */
	private final Map<Long, int[]> occlusionFrames = new HashMap<>();

	/** 本帧剔除判定缓存（key = carKey，value = [是否剔除(1/0), 帧号]）；MTR 双渲染路径共享，避免重复累计帧数。 */
	private final Map<Long, int[]> cullDecisions = new HashMap<>();

	/**
	 * 上一帧「车身路径」（{@code VehicleResource.queue}）的真实模型→世界矩阵。
	 * <p>
	 * MTR 渲染顺序是转向架 → 车身 → 门/显示屏，转向架判定必须发生在车身之前；但转向架矩阵的
	 * 旋转来自轨道切线，弯道上与车身朝向相差半个曲线圆心角，直接拿它做深度判定会把明明可见的
	 * 车厢判成被地形挡住（表现为某些角度下列车整节消失）。因此转向架判定复用上一帧车身矩阵。
	 */
	private final Map<Long, Matrix4f> lastBodyModelMatrices = new HashMap<>();
	/** 对应的帧号，用于清理已消失车厢。 */
	private final Map<Long, Integer> lastBodyModelMatrixFrames = new HashMap<>();
	/** 调试日志：每节车厢最近一次记录的 [时间戳, cull]（周期心跳或状态变化时输出）。 */
	private final Map<Long, long[]> cullDecisionLog = new HashMap<>();

	/**
	 * part / bogie 级遮挡帧数（key = 复合 key，value = [连续全遮挡帧数, 最后更新帧号]）。
	 * 4 档时每个部件、转向架独立累计 5 tick，与车厢级计数互不干扰。
	 */
	private final Map<Long, int[]> subPartOcclusion = new HashMap<>();

	/** 本帧 part 序号，由 DynamicVehicleModelCullMixin 每渲染一个部件递增，作为 part 复合 key 低位。 */
	private int framePartIndex = 0;

	/** 每节车厢最近一次渲染时的锚点（渲染锚点向上2格），key = vehicleId*65536+carNumber，value = [x,y,z,最后更新帧号]。 */
	private final Map<Long, double[]> carAnchors = new HashMap<>();

	/** 帧计数，用于清理已经消失车厢的遮挡状态。 */
	private int frameId = 0;

	/* ===== F3 渲染统计 ===== */

	/** 本帧进入列车组件渲染入口的次数（每个 ModelPropertiesPart.render 调用算一个组件）。 */
	private int frameComponentsTotal = 0;

	/** 本帧实际渲染（未被剔除）的列车组件数。 */
	private int frameComponentsRendered = 0;

	/** 本帧 MTR 渲染的三角面数（VertexArray.draw 累加，索引数/3）。 */
	private int frameTriangles = 0;

	/** 本帧判定为剔除的车厢数。 */
	private int frameCarsCulled = 0;

	/** 本帧判定为剔除的 part / bogie 数（4 档）。 */
	private int frameSubPartsCulled = 0;

	/**
	 * 本帧所有参与剔除的车厢包围盒快照，供调试无深度线框显示被遮挡的车厢。
	 * 每帧在 {@link #clear()} 清空，由 {@link #s1mtr$evaluateCar} 统一登记。
	 */
	private final List<CarBox> liveCarBoxes = new ArrayList<>();

	/** 车厢包围盒快照：中心、长宽、头尾 bogie，以及车辆/车厢编号（HUD 调试标注用）。 */
	public static final class CarBox {
		public final double cx, cy, cz;
		public final double length, width;
		public final Vector head, tail;
		public final long vehicleId;
		public final int carNumber;
		/** 本帧该车厢是否被剔除；由 evaluateCar 在判定完成后写入，供调试线框统一着色。 */
		public boolean culled = false;
		/**
		 * 深度判定实际使用的真实模型部件几何（渲染局部系 AABB + 模型→世界矩阵）。
		 * 轮廓模式据此投影出“判定区域在玩家视角的轮廓”，而非估算 8 角盒。
		 * null 表示本帧无模型数据，调用方回退估算盒。
		 */
		public List<double[]> modelBoxes;
		public Matrix4f modelToWorld;

		CarBox(double cx, double cy, double cz, double length, double width, Vector head, Vector tail,
			   long vehicleId, int carNumber) {
			this.cx = cx; this.cy = cy; this.cz = cz;
			this.length = length; this.width = width;
			this.head = head; this.tail = tail;
			this.vehicleId = vehicleId;
			this.carNumber = carNumber;
		}
	}

	/** 本帧车厢包围盒快照列表（只读）。 */
	public List<CarBox> s1mtr$getLiveCarBoxes() {
		return liveCarBoxes;
	}

	/** 查找本帧已登记的车厢调试盒（同一车厢只保留一个，避免转向架/车身各登记一份重复线框）。 */
	private CarBox findLiveCarBox(long carKey) {
		final long vehicleId = carKey / 65536L;
		final int carNumber = (int) (carKey % 65536L);
		for (int i = 0; i < liveCarBoxes.size(); i++) {
			final CarBox box = liveCarBoxes.get(i);
			if (box.vehicleId == vehicleId && box.carNumber == carNumber) {
				return box;
			}
		}
		return null;
	}

	private CarBox findOrCreateLiveCarBox(long carKey, double cx, double cy, double cz,
										  double carLength, double carWidth, Vector headPos, Vector tailPos) {
		CarBox box = findLiveCarBox(carKey);
		if (box == null) {
			box = new CarBox(cx, cy, cz, carLength, carWidth, headPos, tailPos,
					carKey / 65536L, (int) (carKey % 65536L));
			liveCarBoxes.add(box);
		}
		return box;
	}

	/** 用车身主体的真实模型矩阵修正已登记的调试盒（原地替换，不新增重复线框）。 */
	private void refreshLiveCarBoxModel(long carKey, List<double[]> modelBoxes, Matrix4f modelToWorld) {
		if (!S1mtrConfig.debugSilhouetteMode()) {
			return;
		}
		final CarBox box = findLiveCarBox(carKey);
		if (box != null) {
			box.modelBoxes = modelBoxes;
			box.modelToWorld = modelToWorld;
		}
	}

	/**
	 * 上一帧该车厢车身路径的真实模型→世界矩阵；新车第一帧（或车身路径未渲染）时返回 null，
	 * 调用方应回退到转向架自身矩阵。
	 */
	public Matrix4f s1mtr$getLastBodyModelMatrix(long carKey) {
		return lastBodyModelMatrices.get(carKey);
	}

	/* ===== 调试：真实渲染包围盒快照（轨道段 / 装饰物 / 动态文字） ===== */

	/**
	 * 真实渲染包围盒快照：8 个世界坐标角点 + 标注。
	 * 与 {@link CarBox} 不同，这里直接存已经按实际渲染几何算好的角点，
	 * HUD 只需投影即可画线框，不依赖车厢几何假设。
	 */
	public static final class DebugBox {
		public final double[][] corners;
		public final String label;
		/** 本帧该物件是否被剔除（统一黄色线框 + 超视角指示器）。 */
		public final boolean culled;
		/** true = 轨道段（参与调试精度分档显示），false = 装饰物。 */
		public final boolean rail;

		public DebugBox(double[][] corners, String label, boolean culled, boolean rail) {
			this.corners = corners;
			this.label = label;
			this.culled = culled;
			this.rail = rail;
		}
	}

	/** 本帧所有参与剔除的轨道段/装饰物真实渲染盒（仅调试线框开启时填写）。 */
	private final List<DebugBox> debugBoxes = new ArrayList<>();

	/** 登记真实渲染盒，同时带上本帧剔除结果与类型，供 HUD 统一着色/分档（仅调试线框开启时保留）。 */
	public void s1mtr$addDebugBox(double[][] corners, String label, boolean culled, boolean rail) {
		if (S1mtrConfig.debugGeometryEnabled()) {
			debugBoxes.add(new DebugBox(corners, label, culled, rail));
		}
	}

	/** 本帧真实渲染盒快照列表（只读）。 */
	public List<DebugBox> s1mtr$getDebugBoxes() {
		return debugBoxes;
	}

	/**
	 * 由轴对齐 min/max 生成 8 角（bit0=+x, bit1=+y, bit2=+z），供调试盒使用。
	 */
	public static double[][] s1mtr$boxCorners(double minX, double minY, double minZ,
											  double maxX, double maxY, double maxZ) {
		return new double[][] {
				{minX, minY, minZ}, {maxX, minY, minZ}, {minX, maxY, minZ}, {maxX, maxY, minZ},
				{minX, minY, maxZ}, {maxX, minY, maxZ}, {minX, maxY, maxZ}, {maxX, maxY, maxZ}
		};
	}

	/* ===== 冻结射线（/s1ray freeze / clean） ===== */

	/** 冻结射线列表；每条持有车厢几何快照，检查点按当前配置动态生成。 */
	private final List<FrozenRay> frozenRays = new ArrayList<>();

	/** 方块 -> 订阅它的冻结射线，方块变化时重算这些射线。 */
	private final Map<BlockPos, List<FrozenRay>> blockSubscriptions = new HashMap<>();

	/** freeze 那一刻的相机视点（世界坐标），作为所有射线的终点。 */
	private Vec3d frozenCamPos;

	/** 生成冻结射线检查点所用的精度；配置变化时自动重建。 */
	private int frozenPrecision = -1;

	private boolean freezeActive = false;

	private TrainCullingService() {
	}

	public static TrainCullingService get() {
		return Holder.INSTANCE;
	}

	/** 供 DynamicVehicleModelCullMixin 调用，注册本帧正在渲染的列车。 */
	public void s1mtr$registerRenderedVehicle(VehicleExtension vehicle) {
		renderedVehicles.put(vehicle.getId(), vehicle);
	}

	/** 获取当前渲染中的列车映射（vehicleId -> VehicleExtension）。 */
	public Map<Long, VehicleExtension> s1mtr$getRenderedVehicles() {
		return renderedVehicles;
	}

	/** 渲染时记录车厢真实锚点（渲染锚点向上2格），供 freeze 使用。 */
	public void s1mtr$cacheCarAnchor(long vehicleId, int carNumber, double x, double y, double z) {
		carAnchors.put(vehicleId * 65536L + carNumber, new double[]{x, y, z, frameId});
	}

	/** 读取车厢缓存锚点；未渲染过则返回 null。 */
	public double[] s1mtr$getCarAnchor(long vehicleId, int carNumber) {
		return carAnchors.get(vehicleId * 65536L + carNumber);
	}

	/** 每帧开始时清空渲染缓存，并清理已消失车厢的遮挡状态与锚点（超过 60 帧未更新）。 */
	public void clear() {
		renderedVehicles.clear();
		frameId++;
		occlusionFrames.values().removeIf(state -> frameId - state[1] > 2);
		cullDecisions.values().removeIf(state -> frameId - state[1] > 2);
		subPartOcclusion.values().removeIf(state -> frameId - state[1] > 2);
		staticOcclusion.values().removeIf(state -> frameId - state[2] > 2);
		railSegmentOcclusion.values().removeIf(state -> frameId - state[2] > 2);
		liftOcclusion.values().removeIf(state -> frameId - state[2] > 2);
		carAnchors.values().removeIf(anchor -> frameId - anchor[3] > 60);
		lastBodyModelMatrices.keySet().removeIf(carKey -> {
			final Integer last = lastBodyModelMatrixFrames.get(carKey);
			return last == null || frameId - last > 5;
		});
		lastBodyModelMatrixFrames.keySet().removeIf(carKey -> !lastBodyModelMatrices.containsKey(carKey));
		framePartIndex = 0;
		frameComponentsTotal = 0;
		frameComponentsRendered = 0;
		frameTriangles = 0;
		frameCarsCulled = 0;
		frameSubPartsCulled = 0;
		liveCarBoxes.clear();
		debugBoxes.clear();
	}

	/** 统计一个进入渲染的列车组件。 */
	public void s1mtr$countComponent() {
		frameComponentsTotal++;
	}

	/** 统计一个实际渲染（未被剔除）的列车组件。 */
	public void s1mtr$countRenderedComponent() {
		frameComponentsRendered++;
	}

	/** 组件被剔除，回退渲染计数。 */
	public void s1mtr$countCancelledComponent() {
		frameComponentsRendered--;
	}

	/** 累加本帧 MTR 渲染的三角面数。 */
	public void s1mtr$addTriangles(int count) {
		if (count > 0) {
			frameTriangles += count;
		}
	}

	/** 获取本帧渲染统计文本，供 F3 显示。 */
	public String s1mtr$getRenderStatsText() {
		return "S1MTR cars culled: " + frameCarsCulled
				+ " / parts: " + frameComponentsRendered + "/" + frameComponentsTotal
				+ " / triangles: " + frameTriangles
				+ " / depth: " + DepthCullingService.get().s1mtr$getStatus();
	}

	/**
	 * 车厢可见性延迟判定：连续全遮挡达到 {@link #OCCLUSION_DELAY_TICKS} 帧后才剔除。
	 * 中途任意一帧恢复可见即清零计数，避免在孔洞之间快速闪现。
	 *
	 * @return true 表示本帧应剔除该车厢
	 */
	public boolean s1mtr$shouldCull(long carKey, boolean visible) {
		int[] state = occlusionFrames.get(carKey);
		if (state == null) {
			// 新车厢/新进入视野：直接采用本帧判定，不做"先可见再等 N 帧"的延迟，
			// 否则加载瞬间会先完整渲染（绿色）一段时间才进入剔除。
			state = new int[2];
			state[1] = frameId;
			state[0] = visible ? 0 : OCCLUSION_DELAY_TICKS;
			occlusionFrames.put(carKey, state);
			return !visible;
		}
		// 同一帧内可能先由估算盒评估、再由真实模型几何覆盖判定；滞回计数每帧只累计一次
		if (state[1] == frameId) {
			return state[0] >= OCCLUSION_DELAY_TICKS;
		}
		state[1] = frameId;
		if (visible) {
			state[0] = 0;
			return false;
		}
		state[0]++;
		return state[0] >= OCCLUSION_DELAY_TICKS;
	}

	/** 静态物件（轨道/装饰）遮挡滞回状态（key = 方块坐标打包，value = [当前判定 0可见/1剔除, 候选起始毫秒, 最后更新帧号]）。 */
	private final Map<Long, long[]> staticOcclusion = new HashMap<>();

	/** 轨道分段独立剔除状态（key = 段中心方块坐标，value 同 {@link #staticOcclusion}）。 */
	private final Map<Long, long[]> railSegmentOcclusion = new HashMap<>();

	/** 电梯轿厢遮挡滞回状态（key = lift id，value 同 {@link #staticOcclusion}）。 */
	private final Map<Long, long[]> liftOcclusion = new HashMap<>();

	/** 电梯轿厢是否应剔除（滞回与装饰/轨道同口径：持续遮挡 250ms 才隐藏，可见即时恢复）。 */
	public boolean s1mtr$shouldCullLift(long liftId, boolean visible) {
		if (!S1mtrConfig.trainCullingEnabled()) {
			return false;
		}
		return s1mtr$occlusionHysteresis(liftOcclusion, liftId, visible);
	}

	/** 每帧清理由 getFrameId 判断过期，静态物件使用时间滞回（见 {@link #OCCLUSION_HIDE_MS}）。 */
	public int s1mtr$getFrameId() {
		return frameId;
	}

	/**
	 * 世界点的可见性判定（视锥 + 遮挡），供装饰等物件复用。
	 */
	public boolean s1mtr$isWorldPointVisible(double x, double y, double z) {
		return s1mtr$isWorldPointVisible(x, y, z, true);
	}

	/**
	 * 世界点的可见性判定。
	 *
	 * @param includeFrustum 是否做视锥判定。轨道段传 false：轨道段的视锥由
	 *                        {@link #s1mtr$shouldCullRailSegment} 用整段 AABB 统一判定，
	 *                        {@link #s1mtr$inFrustum} 的圆锥近似比真实视锥更严格，逐点套用会误剔屏幕边缘的段。
	 */
	public boolean s1mtr$isWorldPointVisible(double x, double y, double z, boolean includeFrustum) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null || client.player == null) {
			return true;
		}
		Camera camera = ((top.s1metro.s1mtr.mixin.client.GameRendererAccessor) client.gameRenderer).s1mtr$getCamera();
		if (camera == null) {
			return true;
		}
		return s1mtr$pointVisible(client, camera, camera.getPos(), x, y, z, 0.0, includeFrustum);
	}

	/**
	 * 世界包围盒可见性：整盒先做一次真实视锥判定，再取 8 个角点 + 正中央共 9 点做遮挡判定，
	 * 任一点未被遮挡即视为可见。
	 * <p>
	 * 用于装饰模型：单点判定会在"模型延伸出方块中心"时误剔除，多点能覆盖横向/高度方向的外沿。
	 */
	public boolean s1mtr$isWorldBoxVisible(double minX, double minY, double minZ,
										   double maxX, double maxY, double maxZ) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null || client.player == null) {
			return true;
		}
		Camera camera = ((top.s1metro.s1mtr.mixin.client.GameRendererAccessor) client.gameRenderer).s1mtr$getCamera();
		if (camera == null) {
			return true;
		}
		Vec3d camPos = camera.getPos();

		// 未外扩的真实几何盒：判定"没把握"时用它到屏幕上逐像素核对。
		final double rawMinX = minX;
		final double rawMinY = minY;
		final double rawMinZ = minZ;
		final double rawMaxX = maxX;
		final double rawMaxY = maxY;
		final double rawMaxZ = maxZ;

		// 判定盒冗余：附属模组的"不完整方块"（模型只占方块一部分、或伸出方块外）判定盒贴合真实
		// 几何后，方块边界 + 低分深度像素误差会让盒边缘被判成"被挡"，整件装饰直接消失。
		// 冗余只用于视锥与"中心点可见"的廉价快判；最终是否剔除一律用未外扩的真实盒核对屏幕。
		final double boxCx = (minX + maxX) * 0.5;
		final double boxCy = (minY + maxY) * 0.5;
		final double boxCz = (minZ + maxZ) * 0.5;
		final double camDx = camPos.x - boxCx;
		final double camDy = camPos.y - boxCy;
		final double camDz = camPos.z - boxCz;
		final double distSq = camDx * camDx + camDy * camDy + camDz * camDz;
		final double pad = Math.min(BOX_PADDING_MAX,
				BOX_PADDING_BASE + Math.sqrt(distSq) * BOX_PADDING_PER_BLOCK);
		minX -= pad;
		minY -= pad;
		minZ -= pad;
		maxX += pad;
		maxY += pad;
		maxZ += pad;

		Frustum frustum = s1mtr$currentFrustum();
		boolean frustumChecked = frustum != null;
		if (frustumChecked && !frustum.isVisible(new Box(minX, minY, minZ, maxX, maxY, maxZ))) {
			return false;
		}

		double cx = (minX + maxX) / 2.0;
		double cy = (minY + maxY) / 2.0;
		double cz = (minZ + maxZ) / 2.0;

		final DepthCullingService depth = DepthCullingService.get();
		final boolean depthUsable = s1mtr$depthDecisionUsable(depth, camPos);
		if (depthUsable) {
			// 深度可用时一律用未外扩真实几何盒做逐像素体积核对（与列车同一条判定，也与调试 occ
			// 完全同源）。不再保留"中心点单像素可见即放行"的快路径——那个快路径与体积核对不同源，
			// 会出现"occ=1.00（屏幕上看不见）却是绿框/红框不剔除"（用户多次截图反馈）。
			// 代价由 s1mtr$testWorldBoxVisible 内部的 MAX_VERIFY_PIXELS 上限兜住。
			final Boolean rawVisible = depth.s1mtr$testWorldBoxVisible(client, camPos,
					rawMinX, rawMinY, rawMinZ, rawMaxX, rawMaxY, rawMaxZ);
			if (rawVisible != null) {
				return rawVisible;
			}
		}

		// 深度不可用（射线回退）：用外扩后的盒做点采样，宁可多渲染也不误剔
		final boolean checkFrustum = !frustumChecked;
		if (s1mtr$pointVisible(client, camera, camPos, cx, cy, cz, 0.0, checkFrustum)) {
			return true;
		}
		return s1mtr$pointVisible(client, camera, camPos, minX, minY, minZ, 0.0, checkFrustum)
				|| s1mtr$pointVisible(client, camera, camPos, maxX, minY, minZ, 0.0, checkFrustum)
				|| s1mtr$pointVisible(client, camera, camPos, minX, minY, maxZ, 0.0, checkFrustum)
				|| s1mtr$pointVisible(client, camera, camPos, maxX, minY, maxZ, 0.0, checkFrustum)
				|| s1mtr$pointVisible(client, camera, camPos, minX, maxY, minZ, 0.0, checkFrustum)
				|| s1mtr$pointVisible(client, camera, camPos, maxX, maxY, minZ, 0.0, checkFrustum)
				|| s1mtr$pointVisible(client, camera, camPos, minX, maxY, maxZ, 0.0, checkFrustum)
				|| s1mtr$pointVisible(client, camera, camPos, maxX, maxY, maxZ, 0.0, checkFrustum);
	}

	/**
	 * 静态物件遮挡剔除：带时间滞回——连续遮挡达到 {@link #OCCLUSION_HIDE_MS} 才剔除，
	 * 已剔除的连续可见达到 {@link #OCCLUSION_SHOW_MS} 才恢复。
	 * 远距离射线擦过遮挡方块边缘时命中状态会逐帧翻转，短于滞回窗口的抖动全部滤除。
	 * key 由方块坐标打包，轨道段与装饰方块各自独立累计。
	 */
	public boolean s1mtr$shouldCullStatic(long key, boolean visible) {
		if (!S1mtrConfig.trainCullingEnabled()) {
			return false;
		}
		return s1mtr$occlusionHysteresis(staticOcclusion, key, visible);
	}

	/**
	 * 静态遮挡滞回状态机。
	 * <p>
	 * state = [当前判定(0 可见 / 1 剔除), 候选起始毫秒(0=无候选), 最后更新帧号]。
	 * 判定为剔除须持续遮挡满 {@link #OCCLUSION_HIDE_MS}；恢复渲染即时生效
	 * （{@link #OCCLUSION_SHOW_MS} = 0），不产生"出现滞后"的视觉瑕疵。
	 */
	private boolean s1mtr$occlusionHysteresis(Map<Long, long[]> map, long key, boolean visible) {
		final long now = Util.getMeasuringTimeMs();
		long[] state = map.get(key);
		if (state == null) {
			// 新加载/新进入视野的物件：直接采用本帧判定，不等 HIDE_MS。
			// 否则首次被挡也要先渲染 HIDE_MS（250ms），表现为"加载时先绿一下再进入剔除"。
			state = new long[]{visible ? 0 : 1, 0, frameId};
			map.put(key, state);
			return !visible;
		}
		state[2] = frameId;
		final boolean culled = state[0] != 0;
		long pending = state[1];

		boolean newDecisionVisible;
		if (visible) {
			if (!culled) {
				newDecisionVisible = true;
				pending = 0;
			} else {
				// 已剔除：连续可见满 SHOW_MS 才恢复
				if (pending == 0) {
					pending = now;
				}
				newDecisionVisible = now - pending >= OCCLUSION_SHOW_MS;
				if (newDecisionVisible) {
					pending = 0;
				}
			}
		} else {
			if (culled) {
				newDecisionVisible = false;
				pending = 0;
			} else {
				// 当前可见：连续遮挡满 HIDE_MS 才剔除
				if (pending == 0) {
					pending = now;
				}
				newDecisionVisible = now - pending < OCCLUSION_HIDE_MS;
				if (!newDecisionVisible) {
					pending = 0;
				}
			}
		}

		state[0] = newDecisionVisible ? 0 : 1;
		state[1] = pending;
		return !newDecisionVisible;
	}

	/** /s1ray freeze 最近一次冻结的车厢数量。 */
	private int lastFreezeCarCount;

	/**
	 * 轨道分段剔除：一段取 5 个采样点——模型两端的 4 个角点（每端沿中轴横向 ±{@link #RAIL_CORNER_LATERAL} 格）
	 * 加段正中央一点。前后端中轴与高度均取自轨道自身的定义参数（MTR 传给 renderRail 的几何），
	 * 任一点可见即保留该段。每段经 {@link #s1mtr$occlusionHysteresis} 做时间滞回：
	 * 远距离射线在遮挡方块边缘擦过时命中状态逐帧翻转，滞回窗口内的抖动全部滤除，
	 * 不会表现为铁轨突然消失/出现。每段按 blockPos 独立判定，
	 * 使一条长轨道能逐段消失/出现，而不是整条一起弹出。
	 * <p>
	 * 参数对应 MTR {@code RailMath.renderSegment} 传给 {@code renderRail} 的前 10 个 double：
	 * 后端两侧 (rearAx,rearAz)/(rearBx,rearBz)、前端两侧 (frontAx,frontAz)/(frontBx,frontBz)、
	 * 后端高度 rearY、前端高度 frontY。每端两点取中点得中轴点，连线方向即轨道走向，
	 * 其水平法向为横向，角点统一从中轴沿横向扩 1.25 格。
	 *
	 * @return true 表示本帧应剔除该段
	 */
	public boolean s1mtr$shouldCullRailSegment(
			long key,
			double rearAx, double rearAz, double rearBx, double rearBz,
			double frontAx, double frontAz, double frontBx, double frontBz,
			double rearY, double frontY
	) {
		if (!S1mtrConfig.trainCullingEnabled()) {
			return false;
		}

		// 视锥外立即剔除：MTR 对 32 格以外的段只做相机前方半空间判断（相机空间 z>0），
		// 不做真实 FOV 视锥裁切，屏幕左右/上下外的段仍会调用 renderRail 提交三角面。
		// 近处（在渲染距离内）屏外残留的 MTR 三角面主要就是这些轨道段。
		// 这里用轨道段真实几何的 AABB 做视锥判定，视锥外直接置为剔除态、不走遮挡滞回，
		// 避免转身/低头后仍残留 OCCLUSION_HIDE_MS 的三角面。
		// 真实模型几何优先：轨道由 RailResource（StoredModelResourceBase 子类）渲染时，
		// StoredModelResourceBaseRenderMixin 会把该段真实渲染 AABB 学到本段 blockPos 上，
		// 直接用它替代程序化估算 AABB（含道砟/桥梁/高架高度），真正做到"读模型取大小"。
		final double[] modelBox = top.s1metro.s1mtr.client.render.DecorationGeometryCache
				.s1mtr$getLearnedWorldBox(key);
		final MinecraftClient frustumClient = MinecraftClient.getInstance();
		if (frustumClient != null && frustumClient.world != null && frustumClient.player != null) {
			final Camera camera = ((top.s1metro.s1mtr.mixin.client.GameRendererAccessor) frustumClient.gameRenderer).s1mtr$getCamera();
			if (camera != null) {
				final double pad = 0.2;
				final double minX, maxX, minZ, maxZ, minY, maxY;
				if (modelBox != null) {
					minX = modelBox[0]; minY = modelBox[1]; minZ = modelBox[2];
					maxX = modelBox[3]; maxY = modelBox[4]; maxZ = modelBox[5];
				} else {
					minX = Math.min(Math.min(rearAx, rearBx), Math.min(frontAx, frontBx));
					maxX = Math.max(Math.max(rearAx, rearBx), Math.max(frontAx, frontBx));
					minZ = Math.min(Math.min(rearAz, rearBz), Math.min(frontAz, frontBz));
					maxZ = Math.max(Math.max(rearAz, rearBz), Math.max(frontAz, frontBz));
					minY = Math.min(rearY, frontY) - pad;
					maxY = Math.max(rearY, frontY) + pad;
				}
				if (!s1mtr$boxInFrustum(camera, minX, minY, minZ, maxX, maxY, maxZ)) {
					final long[] state = railSegmentOcclusion.computeIfAbsent(key, k -> new long[]{1, 0, frameId});
					state[0] = 1;
					state[1] = 0;
					state[2] = frameId;
					return true;
				}
			}
		}

		// 深度模式：用轨道段真实渲染盒在低分深度图做体积判定，与调试红/绿线框同一口径，
		// 修复“判定区域全红却不剔除 / 部分露出却被剔除”。深度不可用（Sodium/Iris 等）时回退 DDA。
		boolean visible;
		final DepthCullingService depth = DepthCullingService.get();
		Boolean depthVisible = null;
		if (modelBox != null) {
			// 有真实模型 AABB：直接按它做遮挡判定（与装饰同一套：外扩视锥 + 逐像素体积核对）
			visible = s1mtr$isWorldBoxVisible(modelBox[0], modelBox[1], modelBox[2],
					modelBox[3], modelBox[4], modelBox[5]);
		} else {
			if (S1mtrConfig.trainCullingHighPerf()) {
				depthVisible = depth.s1mtr$railSegmentVisible(
						rearAx, rearAz, rearBx, rearBz, frontAx, frontAz, frontBx, frontBz, rearY, frontY);
			}
			if (depthVisible != null) {
				visible = depthVisible;
			} else {
				final double[][] points = s1mtr$railSegmentCheckPoints(
						rearAx, rearAz, rearBx, rearBz, frontAx, frontAz, frontBx, frontBz, rearY, frontY);
				// 轨道段视锥已在上方单独判定，这里只做遮挡判定。
				visible = false;
				for (double[] p : points) {
					if (s1mtr$isWorldPointVisible(p[0], p[1], p[2], false)) {
						visible = true;
						break;
					}
				}
			}
		}

		boolean cull = s1mtr$occlusionHysteresis(railSegmentOcclusion, key, visible);
		return cull;
	}

	/**
	 * 生成轨道段的 5 个判定点（两端 4 角 + 正中央），供分段遮挡判定使用。
	 * 返回数组每项为 {x, y, z}，顺序：后左、后右、前左、前右、中心。
	 * 所有点在轨道定义高度上统一抬升 {@link #RAIL_POINT_LIFT}，
	 * 使射线从实际可见的轨道模型上方出发，避免凹槽/道床擦边假遮挡。
	 */
	public static double[][] s1mtr$railSegmentCheckPoints(
			double rearAx, double rearAz, double rearBx, double rearBz,
			double frontAx, double frontAz, double frontBx, double frontBz,
			double rearY, double frontY
	) {
		// 每端两角点取中点 = 该端中轴点
		double rearX = (rearAx + rearBx) / 2.0;
		double rearZ = (rearAz + rearBz) / 2.0;
		double frontX = (frontAx + frontBx) / 2.0;
		double frontZ = (frontAz + frontBz) / 2.0;
		// 检查点抬升：脱离凹槽侧壁与道床，从可见模型上方发射线
		rearY += RAIL_POINT_LIFT;
		frontY += RAIL_POINT_LIFT;

		// 轨道走向（水平）与其法向（横向）
		double dx = frontX - rearX;
		double dz = frontZ - rearZ;
		double len = Math.sqrt(dx * dx + dz * dz);
		double lateralX, lateralZ;
		if (len > 1e-6) {
			lateralX = -dz / len;
			lateralZ = dx / len;
		} else {
			// 退化段（两端重合）：横向取固定 X 轴，保证仍有 4 个不同角点
			lateralX = 1.0;
			lateralZ = 0.0;
		}

		double lx = lateralX * RAIL_CORNER_LATERAL;
		double lz = lateralZ * RAIL_CORNER_LATERAL;

		return new double[][]{
				{rearX + lx, rearY, rearZ + lz},
				{rearX - lx, rearY, rearZ - lz},
				{frontX + lx, frontY, frontZ + lz},
				{frontX - lx, frontY, frontZ - lz},
				{(rearX + frontX) / 2.0, (rearY + frontY) / 2.0, (rearZ + frontZ) / 2.0}
		};
	}

	/** 把方块坐标打包为 long key。 */
	public static long s1mtr$packBlockPos(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38) | ((long) (y & 0xFFF) << 26) | (z & 0x3FFFFFF);
	}

	/**
	 * 车厢连接处剔除：连接点位于前后两节车厢之间，按水平距离找到最近的两节车厢，
	 * 只有这两节本帧都被剔除时才剔除连接处，避免单节剔除导致连接处悬空消失。
	 *
	 * @return true 表示本帧应剔除该连接处
	 */
	public boolean s1mtr$shouldCullConnection(double x, double z) {
		if (!S1mtrConfig.trainCullingEnabled()) {
			return false;
		}
		Long nearest = null, second = null;
		double d1 = Double.MAX_VALUE, d2 = Double.MAX_VALUE;
		for (Map.Entry<Long, int[]> entry : cullDecisions.entrySet()) {
			if (entry.getValue()[1] != frameId) {
				continue;
			}
			long key = entry.getKey();
			double[] anchor = carAnchors.get(key);
			if (anchor == null) {
				continue;
			}
			double dx = anchor[0] - x;
			double dz = anchor[2] - z;
			double dist = dx * dx + dz * dz;
			if (dist < d1) {
				d2 = d1; second = nearest;
				d1 = dist; nearest = key;
			} else if (dist < d2) {
				d2 = dist; second = key;
			}
		}
		if (nearest == null || second == null) {
			return false;
		}
		int[] a = cullDecisions.get(nearest);
		int[] b = cullDecisions.get(second);
		return a != null && a[0] == 1 && b != null && b[0] == 1;
	}

	/* ===== 4 档 part / bogie 级独立剔除 ===== */

	/**
	 * 取下一个 part 序号（每个 ModelPropertiesPart 渲染时调用一次）。
	 * 序号仅在一帧内有效，用于构造 part 级复合 key。
	 */
	public int s1mtr$nextPartIndex() {
		return framePartIndex++;
	}

	/** 复位 part 序号（帧清理时调用；clear 已复位，此口供 mixin 显式对齐）。 */
	public void s1mtr$resetPartIndex() {
		framePartIndex = 0;
	}

	/**
	 * part / bogie 独立延迟判定：连续全遮挡达到 {@link #OCCLUSION_DELAY_TICKS} 帧才剔除。
	 * 与车厢级 shouldCull 分开计数，避免 part 判定污染车厢判定。
	 *
	 * @param key      部件唯一 key（carKey 与 part/bogie 序号组合）
	 * @param visible  该部件检查点是否可见
	 * @return true 表示本帧应剔除该部件
	 */
	public boolean s1mtr$shouldCullSubPart(long key, boolean visible) {
		int[] state = subPartOcclusion.get(key);
		if (state == null) {
			// 新部件：直接采用本帧判定（同车厢口径），避免加载后先渲染几帧才剔除
			state = new int[2];
			state[1] = frameId;
			state[0] = visible ? 0 : OCCLUSION_DELAY_TICKS;
			subPartOcclusion.put(key, state);
			if (!visible) {
				frameSubPartsCulled++;
			}
			return !visible;
		}
		state[1] = frameId;
		if (visible) {
			state[0] = 0;
			return false;
		}
		state[0]++;
		boolean cull = state[0] >= OCCLUSION_DELAY_TICKS;
		if (cull) {
			frameSubPartsCulled++;
		}
		return cull;
	}

	/** 统计一个 4 档 part 剔除（在 mixin 判定剔除时调用，与 shouldCullSubPart 二选一）。 */
	public void s1mtr$countSubPartCulled() {
		frameSubPartsCulled++;
	}

	/**
	 * 计算 part 包围盒中心的世界坐标。
	 * <p>
	 * MTR 渲染链：先以车厢锚点平移，再绕 Y(yaw+π) → X(pitch+π) → Z(roll) 旋转，
	 * 最后按 part 局部 (x,y,z) 平移。partDetails.box 已烘焙局部偏移，其中心即
	 * 车厢局部坐标下的部件中心。此处用 head/tail 还原车厢水平朝向（yaw），
	 * 忽略通常很小的 pitch/roll，把局部中心旋转到世界。
	 *
	 * @param boxCenter 部件包围盒中心（车厢局部坐标，已含 addBox 烘焙的偏移）
	 * @param anchorX   车厢渲染锚点世界 X（initialTranslateX，未加 2Y）
	 * @param anchorY   车厢渲染锚点世界 Y（initialTranslateY，未加 2Y）
	 * @param anchorZ   车厢渲染锚点世界 Z（initialTranslateZ，未加 2Y）
	 * @param head      车厢头部 bogie 世界坐标
	 * @param tail      车厢尾部 bogie 世界坐标
	 * @return 世界坐标 {x, y, z}
	 */
	public static double[] s1mtr$partWorldCenter(
			double[] boxCenter, double anchorX, double anchorY, double anchorZ,
			Vector head, Vector tail
	) {
		if (boxCenter == null || head == null || tail == null) {
			return null;
		}
		double dx = tail.x() - head.x();
		double dz = tail.z() - head.z();
		double len = Math.sqrt(dx * dx + dz * dz);
		if (len <= 0.0) {
			return null;
		}
		// 车厢前向单位向量 (fx, fz)；水平右向 = (-fz, fx)
		double fx = dx / len;
		double fz = dz / len;
		// MTR rotateY(yaw+π) 后：局部 +Z → 车厢前向，局部 +X → 右向(符号由 flipped 处理，取绝对值定位即可)。
		// 局部中心 (lx, ly, lz) → 世界 = 车厢锚点 + 右向*lx + up*ly + 前向*lz
		double wx = anchorX + boxCenter[0] * (-fz) + boxCenter[2] * fx;
		double wz = anchorZ + boxCenter[0] * fx + boxCenter[2] * fz;
		return new double[]{wx, anchorY + boxCenter[1], wz};
	}

	/**
	 * 判断单个 part / bogie 检查点是否可见：视锥体与遮挡用同一个点，
	 * 与车厢级 isCarVisible 完全同口径，避免高等级下视锥体与遮挡判定不一致
	 * 导致列车在眼前凭空消失。
	 */
	public static boolean s1mtr$isSubPartVisible(
			MinecraftClient client, Camera camera, Vec3d camPos, double x, double y, double z
	) {
		return s1mtr$pointVisible(client, camera, camPos, x, y, z);
	}

	/**
	 * 采集指定车厢真实 MTR 模型的各部件轴对齐包围盒（模型局部坐标，单位格）。
	 * 通过 {@link VehicleResource#iterateModels} 拿到本车厢实际渲染的
	 * {@code DynamicVehicleModel}，读取其 {@code ModelProperties} 各部件的
	 * {@code PartDetails.box}（已含 Blockbench 旋转与部件偏移）。拿不到时返回 null，
	 * 调用方回退到按车长/车宽估算的车厢 OBB。
	 */
	/**
	 * 真实模型部件包围盒缓存：资源 × carNumber/carCount → 局部 AABB 列表 + 参与合并的模型实例。
	 * 记录模型实例是为了在 MTR 模型 60s 过期重载（或加载进度补齐）后自动失效重算；
	 * 资源对象在资源重载后会被替换，用 WeakHashMap 避免持有旧资源。
	 * 缓存盒列表只读，判定侧不会修改。
	 */
	private static final Map<VehicleResource, Map<Long, CarModelBoxes>> CAR_MODEL_BOX_CACHE = new java.util.WeakHashMap<>();

	private static final class CarModelBoxes {
		final List<DynamicVehicleModel> models;
		final List<double[]> boxes;

		CarModelBoxes(List<DynamicVehicleModel> models, List<double[]> boxes) {
			this.models = models;
			this.boxes = boxes;
		}
	}

	/** 单个 ModelProperties 的部件盒缓存（弱键，资源重载后旧模型自然回收）。 */
	private static final Map<Object, List<double[]>> MODEL_PROPERTIES_BOX_CACHE = new java.util.WeakHashMap<>();
	/**
	 * 缓存时记录模型文件的 Y 偏移：MTR 热重载可能复用同一个 ModelProperties 对象，
	 * 仅靠弱键身份无法感知用户在资源包里改了模型偏移；签名不一致时强制重新采集，
	 * 保证"调了偏移判定跟着动"。
	 */
	private static final Map<Object, Double> MODEL_PROPERTIES_YOFFSET_CACHE = new java.util.WeakHashMap<>();

	/**
	 * 当前正在渲染的 DynamicVehicleModel 上下文：模型局部部件 AABB + 局部→世界矩阵。
	 * 供 ModelPropertiesPart.render 路径（门/显示屏等）复用真实模型几何做剔除判定，
	 * 替代原先只能拿车长/车宽估算车厢盒的口径。
	 */
	private static final ThreadLocal<List<double[]>> CURRENT_MODEL_BOXES = new ThreadLocal<>();
	private static final ThreadLocal<Matrix4f> CURRENT_MODEL_MATRIX = new ThreadLocal<>();

	public static void s1mtr$pushModelRenderContext(
			org.mtr.mod.resource.ModelProperties properties, StoredMatrixTransformations st) {
		CURRENT_MODEL_BOXES.set(properties == null ? null : s1mtr$getModelPropertiesBoxes(properties));
		CURRENT_MODEL_MATRIX.set(s1mtr$getCarWorldMatrix(st));
	}

	/** 旧渲染路径入口：按当前 DynamicVehicleModel 实例取真实几何（含全部模型），失败再按 ModelProperties 兜底。 */
	public static void s1mtr$pushModelRenderContext(DynamicVehicleModel model, StoredMatrixTransformations st) {
		List<double[]> boxes = null;
		if (model != null) {
			boxes = s1mtr$getDvmBoxes(model);
			if (boxes == null || boxes.isEmpty()) {
				boxes = model.modelProperties == null ? null : s1mtr$getModelPropertiesBoxes(model.modelProperties);
			}
		}
		CURRENT_MODEL_BOXES.set(boxes);
		CURRENT_MODEL_MATRIX.set(s1mtr$getCarWorldMatrix(st));
	}

	public static void s1mtr$popModelRenderContext() {
		CURRENT_MODEL_BOXES.remove();
		CURRENT_MODEL_MATRIX.remove();
	}

	public static List<double[]> s1mtr$currentModelBoxes() {
		return CURRENT_MODEL_BOXES.get();
	}

	public static Matrix4f s1mtr$currentModelMatrix() {
		return CURRENT_MODEL_MATRIX.get();
	}

	/**
	 * 采集单个 {@code ModelProperties} 下所有部件的 AABB（渲染局部坐标）。
	 * 结果按 ModelProperties 对象身份缓存，供 DynamicVehicleModel.render 路径复用。
	 */
	public static List<double[]> s1mtr$getModelPropertiesBoxes(org.mtr.mod.resource.ModelProperties properties) {
		if (properties == null) {
			return null;
		}
		// 签名包含模型文件 Y 偏移与 part 数量：资源包热调模型后判定盒必须跟着变，
		// 不能因为 MTR 复用了 ModelProperties 对象就继续吃旧缓存。
		final double signature = properties.getModelYOffset();
		synchronized (MODEL_PROPERTIES_BOX_CACHE) {
			if (MODEL_PROPERTIES_BOX_CACHE.containsKey(properties)) {
				final Double cachedSig = MODEL_PROPERTIES_YOFFSET_CACHE.get(properties);
				if (cachedSig != null && Math.abs(cachedSig - signature) < 1.0e-6) {
					return MODEL_PROPERTIES_BOX_CACHE.get(properties);
				}
			}
		}
		final List<double[]> boxes = new ArrayList<>();
		s1mtr$collectModelBoxes(properties, boxes);
		final List<double[]> result = boxes.isEmpty() ? null : boxes;
		synchronized (MODEL_PROPERTIES_BOX_CACHE) {
			MODEL_PROPERTIES_BOX_CACHE.put(properties, result);
			MODEL_PROPERTIES_YOFFSET_CACHE.put(properties, signature);
		}
		return result;
	}

	/**
	 * 单个 DVM 的真实渲染局部几何盒：优先用捕获的真实顶点（含分组变换/旋转/偏移/OBJ 缩放），
	 * 仅在未启用优化渲染的旧路径回退 PartDetails 盒。不可用返回 null。
	 */
	public static List<double[]> s1mtr$getDvmBoxes(DynamicVehicleModel dvm) {
		if (dvm == null) {
			return null;
		}
		try {
			final ModelGeometryService.Geometry geometry = ModelGeometryService.s1mtr$getGeometry(dvm);
			if (geometry != null) {
				return geometry.boxes.isEmpty() ? null : geometry.boxes;
			}
		} catch (Throwable ignored) {
		}
		if (!OptimizedRenderer.hasOptimizedRendering() && dvm.modelProperties != null) {
			final List<double[]> boxes = new ArrayList<>();
			s1mtr$collectModelBoxes(dvm.modelProperties, boxes);
			return boxes.isEmpty() ? null : boxes;
		}
		return null;
	}

	public static List<double[]> s1mtr$getCarModelBoxes(VehicleResource resource, int carNumber, int carCount) {
		if (resource == null) {
			return null;
		}
		// 与 MTR 原始 VehicleResource.queue 同口径先触发车型缓存初始化（也让被剔除的车仍能按 tick 加载模型）
		try {
			resource.getCachedVehicleResource(carNumber, carCount, false);
		} catch (Throwable ignored) {
		}
		final ObjectArrayList<VehicleModel> modelList;
		try {
			modelList = ((VehicleResourceAccessor) (Object) resource).s1mtr$getAllModels(carNumber, carCount);
		} catch (Throwable ignored) {
			return null;
		}
		if (modelList == null || modelList.isEmpty()) {
			return null;
		}
		final long cacheKey = ((long) carNumber << 32) | (carCount & 0xFFFFFFFFL);
		// 热路径零分配：先按“当前已加载 DVM 实例列表”与缓存比对；命中直接返回只读盒列表
		synchronized (CAR_MODEL_BOX_CACHE) {
			final Map<Long, CarModelBoxes> perResource = CAR_MODEL_BOX_CACHE.get(resource);
			if (perResource != null) {
				final CarModelBoxes cached = perResource.get(cacheKey);
				if (cached != null && s1mtr$matchesModels(cached.models, modelList)) {
					return cached.boxes;
				}
			}
		}
		final List<DynamicVehicleModel> models = new ArrayList<>(modelList.size());
		for (int i = 0; i < modelList.size(); i++) {
			final VehicleModel vehicleModel = modelList.get(i);
			if (vehicleModel == null) {
				continue;
			}
			final DynamicVehicleModel dvm = s1mtr$getLoadedModel(vehicleModel);
			if (dvm == null) {
				// 不强制加载：MTR 每 tick 只允许重建一个缓存模型，
				// 未全部就绪时返回 null 回退估算盒（绝不用缺了端部模型的半套盒误剔）。
				return null;
			}
			models.add(dvm);
		}
		if (models.isEmpty()) {
			return null;
		}
		final List<double[]> boxes = new ArrayList<>();
		for (DynamicVehicleModel dvm : models) {
			final List<double[]> modelBoxes = s1mtr$getDvmBoxes(dvm);
			if (modelBoxes == null) {
				// 任一模型几何未就绪也不缓存半套盒
				return null;
			}
			boxes.addAll(modelBoxes);
		}
		if (boxes.isEmpty()) {
			return null;
		}
		synchronized (CAR_MODEL_BOX_CACHE) {
			CAR_MODEL_BOX_CACHE.computeIfAbsent(resource, r -> new HashMap<>())
					.put(cacheKey, new CarModelBoxes(models, boxes));
		}
		return boxes;
	}

	private static DynamicVehicleModel s1mtr$getLoadedModel(VehicleModel vehicleModel) {
		try {
			return ((VehicleModelAccessor) (Object) vehicleModel).s1mtr$getCachedModel().getData(false);
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static boolean s1mtr$matchesModels(List<DynamicVehicleModel> cachedModels, ObjectArrayList<VehicleModel> modelList) {
		int idx = 0;
		for (int i = 0; i < modelList.size(); i++) {
			final VehicleModel vehicleModel = modelList.get(i);
			if (vehicleModel == null) {
				continue;
			}
			final DynamicVehicleModel dvm = s1mtr$getLoadedModel(vehicleModel);
			if (dvm == null || idx >= cachedModels.size() || cachedModels.get(idx) != dvm) {
				return false;
			}
			idx++;
		}
		return idx > 0 && idx == cachedModels.size();
	}

	/**
	 * 采集一个 ModelProperties 的渲染局部系部件盒（供装饰物件 OBJ/bbmodel 几何兜底分析复用）。
	 */
	public static List<double[]> s1mtr$collectModelBoxes(
			org.mtr.mod.resource.ModelProperties properties) {
		final List<double[]> boxes = new ArrayList<>();
		s1mtr$collectModelBoxes(properties, boxes);
		return boxes;
	}

	/** 把一个 ModelProperties 下的部件盒追加到 boxes（坐标已翻回渲染局部系）。 */
	private static void s1mtr$collectModelBoxes(
			org.mtr.mod.resource.ModelProperties properties, List<double[]> boxes) {
		if (properties == null || boxes == null) {
			return;
		}
		final ObjectArrayList<ModelPropertiesPart> parts;
		try {
			parts = ((ModelPropertiesAccessor) (Object) properties).s1mtr$getParts();
		} catch (Throwable ignored) {
			return;
		}
		if (parts == null) {
			return;
		}
		for (ModelPropertiesPart part : parts) {
			if (part == null) {
				continue;
			}
			final ObjectArrayList<?> details;
			try {
				details = ((ModelPropertiesPartAccessor) (Object) part).s1mtr$getPartDetailsList();
			} catch (Throwable ignored) {
				continue;
			}
			if (details == null) {
				continue;
			}
			for (Object detail : details) {
				try {
					final org.mtr.mapping.holder.Box box = ((PartDetailsAccessor) detail).s1mtr$getBox();
					if (box == null) {
						continue;
					}
					double minX = box.getMinXMapped(), minY = box.getMinYMapped(), minZ = box.getMinZMapped();
					double maxX = box.getMaxXMapped(), maxY = box.getMaxYMapped(), maxZ = box.getMaxZMapped();
					if (Double.isNaN(minX) || Double.isNaN(minY) || Double.isNaN(minZ)
							|| Double.isNaN(maxX) || Double.isNaN(maxY) || Double.isNaN(maxZ)) {
						continue;
					}
					if (minX > maxX) { final double t = minX; minX = maxX; maxX = t; }
					if (minY > maxY) { final double t = minY; minY = maxY; maxY = t; }
					if (minZ > maxZ) { final double t = minZ; minZ = maxZ; maxZ = t; }
					// MTR 旧模型坐标链（反编译 ModelPropertiesPart / BlockbenchElement 确认）：
					//  1) setModelPart() 构造 box 时三轴取反：-(v + offset)/16，Y 另叠加 modelYOffset；
					//  2) addBox() 只对 X/Z 按 flipped 符号翻回并加 x/z 偏移，Y 仅加 y/16、不翻转。
					// 结果：PartDetails.box 的 X/Z 已与渲染 cuboid 同口径，唯独 Y 仍是反的
					// （判定轮廓相对车体上下颠倒）。旧模型里实际只有列车长度方向的少数方块带偏移，
					// 所以这里只补翻 Y；X/Z 保持 addBox 烘焙结果，不再动。
					final double flipYMin = -maxY;
					maxY = -minY;
					minY = flipYMin;
					// 退化薄片扩 0.01，保证 slab 求交稳定
					if (maxX - minX < 0.01) { minX -= 0.01; maxX += 0.01; }
					if (maxY - minY < 0.01) { minY -= 0.01; maxY += 0.01; }
					if (maxZ - minZ < 0.01) { minZ -= 0.01; maxZ += 0.01; }
					// 过滤明显异常的巨框，避免渲染残留数据污染判定
					if ((maxX - minX) > 200.0 || (maxY - minY) > 200.0 || (maxZ - minZ) > 200.0) {
						continue;
					}
					boxes.add(new double[]{minX, minY, minZ, maxX, maxY, maxZ});
				} catch (Throwable ignored) {
				}
			}
		}
	}

	/**
	 * 把车厢的 {@link StoredMatrixTransformations} 求值为模型局部坐标 → 世界坐标的完整变换矩阵。
	 * 直接复用 MTR 自己的变换消费者（transformations 列表里是按车厢位置/朝向追加的平移旋转），
	 * 传入零视点得到世界坐标矩阵（与 {@code VehicleResource.queue} 实际渲染所用矩阵一致）。
	 * 玩家乘坐列车时 MTR 用相机相对坐标（useDefaultOffset=false），返回 null 走估算兜底。
	 */
	public static Matrix4f s1mtr$getCarWorldMatrix(StoredMatrixTransformations st) {
		if (st == null || !st.useDefaultOffset) {
			return null;
		}
		try {
			final Matrix4f out = new Matrix4f();
			final boolean[] ok = {false};
			GraphicsHolder.createInstanceSafe(new MatrixStack(), layer -> null, holder -> {
				st.transform(holder, new Vector3d(0.0, 0.0, 0.0));
				out.set(((GraphicsHolderAccessor) (Object) holder)
						.s1mtr$getMatrixStack().peek().getPositionMatrix());
				ok[0] = true;
			});
			return ok[0] ? out : null;
		} catch (Throwable ignored) {
			return null;
		}
	}

	/**
	 * 车厢是否应被剔除（同一帧内对同一车厢只判定一次，结果缓存）。
	 * <p>
	 * MTR 车厢有两条渲染路径：优化模型路径（VehicleResource.queue → OptimizedRenderer，渲染车身主体）
	 * 与旧模型路径（ModelPropertiesPart.render，渲染门/显示屏等附属部件）。两条路径都会对本车厢
	 * 调用本方法；若各自累计 5 tick 计数，帧数会翻倍、延迟判定失准。因此按帧按车厢缓存
	 * 可见性判定与 shouldCull 结果，保证每帧只累计一次。
	 * <p>
	 * 高性能剔除（BETA）开启时优先用 {@link DepthCullingService} 的当前帧地形深度判定；
	 * 深度数据不可用（如装了 Sodium/Iris）时回落旧射线逻辑。
	 *
	 * @return true 表示本帧应剔除该车厢的全部渲染
	 */
	public boolean s1mtr$evaluateCar(
			MinecraftClient client, Camera camera, Vec3d camPos,
			long carKey, double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		return s1mtr$evaluateCar(client, camera, camPos, carKey, cx, cy, cz,
				precision, carLength, carWidth, headPos, tailPos, null, null);
	}

	/**
	 * 带真实模型信息的车厢剔除判定：{@code modelBoxes} 为车厢模型局部坐标下的
	 * 各部件 AABB，{@code modelToWorld} 为模型局部→世界矩阵；两者任为空时
	 * 深度判定回退按车长/车宽估算的车厢 OBB。
	 */
	public boolean s1mtr$evaluateCar(
			MinecraftClient client, Camera camera, Vec3d camPos,
			long carKey, double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos,
			List<double[]> modelBoxes, Matrix4f modelToWorld
	) {
		return s1mtr$evaluateCar(client, camera, camPos, carKey, cx, cy, cz,
				precision, carLength, carWidth, headPos, tailPos, modelBoxes, modelToWorld, DEBUG_MODEL_NORMAL);
	}

	/**
	 * 调试轮廓的模型矩阵来源：
	 * <ul>
	 *     <li>{@link #DEBUG_MODEL_NORMAL}：普通调用，首次登记时附带模型盒；</li>
	 *     <li>{@link #DEBUG_MODEL_BODY}：车身主体路径，矩阵与车身渲染完全一致，可修正/覆盖同一帧已登记的调试盒；</li>
	 *     <li>{@link #DEBUG_MODEL_BOGIE}：转向架路径，矩阵是 T(offset)*M_bogie（旋转来自转向架切线，
	 *     弯道上与车身不一致），只用于剔除判定，绝不能拿来画判定框轮廓。</li>
	 * </ul>
	 */
	public static final int DEBUG_MODEL_NORMAL = 0;
	public static final int DEBUG_MODEL_BODY = 1;
	public static final int DEBUG_MODEL_BOGIE = 2;

	/**
	 * 带真实模型信息的车厢剔除判定：{@code modelBoxes} 为车厢模型局部坐标下的
	 * 各部件 AABB，{@code modelToWorld} 为模型局部→世界矩阵；两者任为空时
	 * 深度判定回退按车长/车宽估算的车厢 OBB。
	 * {@code debugModelKind} 决定调试轮廓如何取用这个矩阵，见 {@link #DEBUG_MODEL_NORMAL} 等常量。
	 */
	public boolean s1mtr$evaluateCar(
			MinecraftClient client, Camera camera, Vec3d camPos,
			long carKey, double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos,
			List<double[]> modelBoxes, Matrix4f modelToWorld, int debugModelKind
	) {
		// 剔除总开关是唯一硬闸门：关闭后任何路径（含 0 档深度隐藏的调试视觉）都不得剔除
		if (!S1mtrConfig.trainCullingEnabled()) {
			return false;
		}
		final boolean hasModel = modelBoxes != null && !modelBoxes.isEmpty() && modelToWorld != null;
		// 转向架矩阵在弯道上与车身矩阵旋转不同，不能用于画判定框轮廓
		final boolean attachDebugModel = hasModel && debugModelKind != DEBUG_MODEL_BOGIE;
		// 车身路径的矩阵是唯一与渲染完全一致的矩阵：记录下来供下一帧转向架判定复用
		if (hasModel && debugModelKind == DEBUG_MODEL_BODY) {
			lastBodyModelMatrices.put(carKey, new Matrix4f(modelToWorld));
			lastBodyModelMatrixFrames.put(carKey, frameId);
		}
		int[] cached = cullDecisions.get(carKey);
		// 缓存带来源位：真实模型几何判定（source=1）一旦给出就压过同帧的估算盒结果；
		// 估算盒先到时允许被模型判定覆盖重算，避免贴车屏外场景被估算盒钉死为可见。
		if (cached != null && cached[1] == frameId && (!hasModel || cached[2] == 1)) {
			// 转向架总是先于车身渲染：它登记的车厢调试盒用的是近似矩阵，这里用车身的真实矩阵就地修正，
			// 否则轮廓会相对车体整体旋转/偏移（弯道上尤其明显）。
			if (attachDebugModel && debugModelKind == DEBUG_MODEL_BODY) {
				refreshLiveCarBoxModel(carKey, modelBoxes, modelToWorld);
			}
			return cached[0] == 1;
		}
		// 调试：登记本帧车厢包围盒（无深度线框显示被遮挡车厢用）
		final CarBox debugCarBox;
		if (S1mtrConfig.debugGeometryEnabled()) {
			debugCarBox = findOrCreateLiveCarBox(carKey, cx, cy, cz, carLength, carWidth, headPos, tailPos);
			// 轮廓模式需要真实判定几何；仅在开关开启时保留引用，平时零开销
			if (S1mtrConfig.debugSilhouetteMode() && attachDebugModel) {
				debugCarBox.modelBoxes = modelBoxes;
				debugCarBox.modelToWorld = modelToWorld;
			}
		} else {
			debugCarBox = null;
		}
		if (S1mtrConfig.debugWorldHideMode()) {
			// 深度模式（0 档 + 灰度深度图）：MTR 物件全时剔除（只保留世界空间线框骨架），跳过昂贵的可见性/深度采样
			if (debugCarBox != null) {
				debugCarBox.culled = true;
			}
			cullDecisions.put(carKey, new int[]{1, frameId, 1});
			frameCarsCulled++;
			return true;
		}
		boolean visible;
		if (S1mtrConfig.trainCullingHighPerf()) {
			Boolean depthVisible = DepthCullingService.get().s1mtr$testCarVisible(
					client, camPos, cx, cy, cz,
					carLength, carWidth, headPos, tailPos,
					modelBoxes, modelToWorld);
			if (depthVisible != null) {
				visible = depthVisible;
			} else {
				visible = isCarVisible(client, camera, camPos, cx, cy, cz,
						precision, carLength, carWidth, headPos, tailPos);
			}
		} else {
			visible = isCarVisible(client, camera, camPos, cx, cy, cz,
					precision, carLength, carWidth, headPos, tailPos);
		}
		boolean cull = s1mtr$shouldCull(carKey, visible);
		if (debugCarBox != null) {
			debugCarBox.culled = cull;
		}
		cullDecisions.put(carKey, new int[]{cull ? 1 : 0, frameId, hasModel ? 1 : 0});
		s1mtr$logCarDecision(carKey, visible, cull, modelBoxes, modelToWorld,
				camPos, cx, cy, cz, carLength, carWidth, precision);
		if (cull) {
			frameCarsCulled++;
		}
		return cull;
	}

	/** 诊断日志（变化即打，平时 3 秒心跳）：区分模型几何判定与估算盒，便于定位屏外残留三角面。 */
	private void s1mtr$logCarDecision(
			long carKey, boolean visible, boolean cull,
			List<double[]> modelBoxes, Matrix4f modelToWorld,
			Vec3d camPos, double cx, double cy, double cz,
			double carLength, double carWidth, int precision) {
		// 诊断日志只在调试模式下输出：正常游玩时每车厢每几秒的格式化/IO 不再产生
		if (!S1mtrConfig.debugMode()) {
			return;
		}
		final long now = System.currentTimeMillis();
		final long cullBit = cull ? 1L : 0L;
		final long[] last = cullDecisionLog.get(carKey);
		if (last != null && last[1] == cullBit && now - last[0] < 5000L) {
			return;
		}
		cullDecisionLog.put(carKey, new long[]{now, cullBit});
		final boolean hasModel = modelBoxes != null && !modelBoxes.isEmpty() && modelToWorld != null;
		top.s1metro.s1mtr.S1mtraddon.LOGGER.info(
				"[s1cull] car={}/{} vis={} cull={} src={} boxes={} mat={} cam=({},{},{}) center=({},{},{}) len={} wid={} prec={}",
				carKey / 65536L, carKey % 65536L, visible, cull,
				hasModel ? "model" : "est",
				modelBoxes == null ? 0 : modelBoxes.size(),
				modelToWorld != null,
				camPos.x, camPos.y, camPos.z, cx, cy, cz, carLength, carWidth, precision);
	}

	/* ===== 冻结射线管理 ===== */

	/**
	 * 冻结当前所有车厢的几何快照 + 相机视点。会先清除上一次 freeze 的所有射线与订阅。
	 *
	 * @return 冻结的车厢数量
	 */
	public int s1mtr$freeze(MinecraftClient client, Vec3d camPos) {
		s1mtr$clearFreeze();
		if (client == null || camPos == null) {
			return 0;
		}

		frozenCamPos = camPos;
		frozenPrecision = S1mtrConfig.trainCullingPrecision();
		freezeActive = true;

		int carCount = 0;
		Iterator<VehicleExtension> it = MinecraftClientData.getInstance().vehicles.iterator();
		while (it.hasNext()) {
			VehicleExtension vehicle = it.next();
			try {
				ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
						vehicle.getVehicleCarsAndPositions();
				if (cars == null) {
					continue;
				}
				for (int i = 0; i < cars.size(); i++) {
					ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>> carEntry = cars.get(i);
					VehicleCar car = carEntry.left();
					ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> positions = carEntry.right();
					if (car == null || positions == null || positions.isEmpty()) {
						continue;
					}
					Vector headPos = positions.get(0).left();
					Vector tailPos = positions.get(positions.size() - 1).left();
					if (headPos == null || tailPos == null) {
						continue;
					}

					// 优先用渲染 mixin 缓存的真实渲染锚点（向上2格），保证与剔除计算完全一致；
					// 未渲染过的车厢 fallback 到 bogie 中点 +2
					double[] cachedAnchor = s1mtr$getCarAnchor(vehicle.getId(), i);
					double cx, cy, cz;
					if (cachedAnchor != null) {
						cx = cachedAnchor[0];
						cy = cachedAnchor[1];
						cz = cachedAnchor[2];
					} else {
						cx = (headPos.x() + tailPos.x()) / 2.0;
						cy = (headPos.y() + tailPos.y()) / 2.0 + 2.0;
						cz = (headPos.z() + tailPos.z()) / 2.0;
					}
					// 复制向量值作为快照，避免 MTR 后续帧复用对象导致几何漂移
					Vector head = new Vector(headPos.x(), headPos.y(), headPos.z());
					Vector tail = new Vector(tailPos.x(), tailPos.y(), tailPos.z());
					frozenRays.add(new FrozenRay(cx, cy, cz, car.getLength(), car.getWidth(), head, tail));
					carCount++;
				}
			} catch (Exception ignored) {
			}
		}

		lastFreezeCarCount = carCount;
		s1mtr$rebuildAll(client.world);
		return carCount;
	}

	/** 最近一次 freeze 冻结的车厢数。 */
	public int s1mtr$getLastFreezeCarCount() {
		return lastFreezeCarCount;
	}

	/** 清除所有冻结射线、相机视点与方块订阅。 */
	public void s1mtr$clearFreeze() {
		frozenRays.clear();
		blockSubscriptions.clear();
		frozenCamPos = null;
		freezeActive = false;
		frozenPrecision = -1;
		lastFreezeCarCount = 0;
	}

	/**
	 * 同步配置中的精度档位。精度变化时按当前配置重新生成检查点并重建订阅，
	 * 这样调试时改配置无需重新执行 /s1ray freeze。
	 */
	public void s1mtr$syncPrecision() {
		if (!freezeActive) {
			return;
		}
		int precision = S1mtrConfig.trainCullingPrecision();
		if (precision == frozenPrecision) {
			return;
		}
		frozenPrecision = precision;
		MinecraftClient client = MinecraftClient.getInstance();
		s1mtr$rebuildAll(client == null ? null : client.world);
	}

	/** 方块更新回调：重算所有订阅了该方块的射线。 */
	public void s1mtr$onBlockChanged(BlockPos pos) {
		if (!freezeActive || pos == null) {
			return;
		}
		List<FrozenRay> rays = blockSubscriptions.get(pos);
		if (rays == null || rays.isEmpty()) {
			return;
		}
		MinecraftClient client = MinecraftClient.getInstance();
		ClientWorld world = client == null ? null : client.world;
		if (world == null) {
			return;
		}
		for (FrozenRay ray : rays) {
			ray.computeSegments(world);
		}
	}

	/** 获取冻结射线列表（渲染器读取其 segments）。 */
	public List<FrozenRay> s1mtr$getFrozenRays() {
		return frozenRays;
	}

	/** freeze 那一刻的相机视点世界坐标（深度模式下画相机线框用）；未冻结返回 null。 */
	public Vec3d s1mtr$getFrozenCamPos() {
		return frozenCamPos;
	}

	/** 是否有活动冻结射线。 */
	public boolean s1mtr$isFreezeActive() {
		return freezeActive;
	}

	/** 重建所有射线的检查点、订阅与段。 */
	private void s1mtr$rebuildAll(ClientWorld world) {
		blockSubscriptions.clear();
		if (!freezeActive || frozenCamPos == null || world == null) {
			return;
		}
		for (FrozenRay ray : frozenRays) {
			ray.refreshCheckPoints(frozenPrecision);
			ray.refreshSubscriptions();
			for (BlockPos pos : ray.subscribedBlocks) {
				blockSubscriptions.computeIfAbsent(pos, k -> new ArrayList<>()).add(ray);
			}
			ray.computeSegments(world);
		}
	}

	/**
	 * 一条冻结的车厢射线：持有车厢几何快照，检查点与段按当前配置动态生成。
	 * 段格式 [x1,y1,z1,x2,y2,z2,color]，终点为首个不透明方块处（无阻挡则为冻结相机视点）。
	 */
	public static final class FrozenRay {
		final double camX, camY, camZ;
		final double cx, cy, cz;
		final double carLength, carWidth;
		final Vector head, tail;
		/** 列车前向单位向量（水平）：head→tail，与 /getcarpos 朝向口径一致。 */
		public final double frontDirX, frontDirZ;
		/** 车头端面中心世界坐标：锚点沿前向推 halfLen。 */
		public final double frontX, frontY, frontZ;

		final List<double[]> checkPoints = new ArrayList<>();
		final Set<BlockPos> subscribedBlocks = new HashSet<>();
		/** 当前渲染段：[x1,y1,z1,x2,y2,z2,r,g,b]，终点截断于阻挡方块。 */
		public final List<double[]> segments = new ArrayList<>();

		/** 车厢中心（渲染锚点 +2Y，与深度判定同口径）。 */
		public double getCx() { return cx; }
		public double getCy() { return cy; }
		public double getCz() { return cz; }
		public double getCarLength() { return carLength; }
		public double getCarWidth() { return carWidth; }
		public Vector getHead() { return head; }
		public Vector getTail() { return tail; }

		/** 车厢射线构造。 */
		FrozenRay(double cx, double cy, double cz, double carLength, double carWidth, Vector head, Vector tail) {
			Vec3d cam = TrainCullingService.get().frozenCamPos;
			this.camX = cam == null ? 0.0 : cam.x;
			this.camY = cam == null ? 0.0 : cam.y;
			this.camZ = cam == null ? 0.0 : cam.z;
			this.cx = cx;
			this.cy = cy;
			this.cz = cz;
			this.carLength = carLength;
			this.carWidth = carWidth;
			this.head = head;
			this.tail = tail;

			// 前向 = head→tail（positions.get(0)→末位），与 /getcarpos 朝向口径一致
			double hdx = head == null || tail == null ? 0.0 : tail.x() - head.x();
			double hdz = head == null || tail == null ? 0.0 : tail.z() - head.z();
			double hLen = Math.sqrt(hdx * hdx + hdz * hdz);
			if (hLen > 1e-6) {
				this.frontDirX = hdx / hLen;
				this.frontDirZ = hdz / hLen;
			} else {
				this.frontDirX = 0.0;
				this.frontDirZ = 0.0;
			}
			double halfLen = Math.max(0.0, carLength - CAR_LENGTH_INSET) / 2.0;
			this.frontX = cx + this.frontDirX * halfLen;
			this.frontY = cy;
			this.frontZ = cz + this.frontDirZ * halfLen;
		}

		/** 按档位动态生成检查点。 */
		void refreshCheckPoints(int precision) {
			checkPoints.clear();
			checkPoints.addAll(s1mtr$generateCheckPoints(cx, cy, cz, precision, carLength, carWidth, head, tail));
		}

		/** 收集检查点到冻结相机之间经过的所有方块，作为方块更新订阅区域。 */
		void refreshSubscriptions() {
			subscribedBlocks.clear();
			for (double[] p : checkPoints) {
				collectPath(p[0], p[1], p[2], subscribedBlocks);
			}
		}

		/**
		 * 重算每条检查点射线的截断终点与颜色。
		 * 被阻挡线为红色；未阻挡线按本车厢被阻挡比例从白色过渡到黄色（比例越高越黄）。
		 */
		void computeSegments(ClientWorld world) {
			segments.clear();
			int total = checkPoints.size();
			if (total == 0) {
				return;
			}

			// 先算出每条射线的终点与阻挡状态，暂存于 blockedFlags
			boolean[] blockedFlags = new boolean[total];
			double[][] endpoints = new double[total][3];
			int blockedCount = 0;
			for (int idx = 0; idx < total; idx++) {
				double[] p = checkPoints.get(idx);
				RayOcclusion occ = s1mtr$traceRay(world,
						p[0], p[1], p[2], camX, camY, camZ);
				blockedFlags[idx] = occ.blocked;
				endpoints[idx] = new double[]{occ.endX, occ.endY, occ.endZ};
				if (occ.blocked) {
					blockedCount++;
				}
			}

			// 白 -> 黄：R 保持 1，G 保持 1，B 从 1 降到 0；红单独留给被阻挡线
			double occlusionRatio = (double) blockedCount / total;
			for (int idx = 0; idx < total; idx++) {
				double[] p = checkPoints.get(idx);
				double[] e = endpoints[idx];
				float r, g, b;
				if (blockedFlags[idx]) {
					r = 1.0f; g = 0.0f; b = 0.0f;
				} else {
					r = 1.0f;
					g = 1.0f;
					b = (float) (1.0 - occlusionRatio);
				}
				segments.add(new double[]{p[0], p[1], p[2], e[0], e[1], e[2], r, g, b});
			}
		}

		/** 采样单个检查点到相机之间的方块（去重）。 */
		private void collectPath(double x, double y, double z, Set<BlockPos> out) {
			double dx = camX - x;
			double dy = camY - y;
			double dz = camZ - z;
			double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
			int steps = Math.max(1, Math.min(MAX_RAY_STEPS, (int) (len / RAY_STEP)));
			for (int i = 1; i < steps; i++) {
				out.add(BlockPos.ofFloored(
						x + dx * i / steps,
						y + dy * i / steps,
						z + dz * i / steps
				));
			}
		}
	}

	/** 车厢几何快照：头尾 bogie 位置、长度、宽度。 */
	public static final class CarGeometry {
		public final Vector head;
		public final Vector tail;
		public final double length;
		public final double width;

		CarGeometry(Vector head, Vector tail, double length, double width) {
			this.head = head;
			this.tail = tail;
			this.length = length;
			this.width = width;
		}
	}

	/**
	 * 从 MTR 车辆中提取指定车厢的几何（头尾 bogie、长度、宽度）。
	 * 供两条渲染路径共用，避免各自重复实现产生口径差异。
	 */
	public static CarGeometry s1mtr$getCarGeometry(VehicleExtension vehicle, int carNumber) {
		if (vehicle == null) {
			return null;
		}
		try {
			ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
					vehicle.getVehicleCarsAndPositions();
			if (cars == null || carNumber < 0 || carNumber >= cars.size()) {
				return null;
			}
			ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>> entry = cars.get(carNumber);
			VehicleCar car = entry.left();
			ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> positions = entry.right();
			if (car == null || positions == null || positions.isEmpty()) {
				return null;
			}
			Vector head = positions.get(0).left();
			Vector tail = positions.get(positions.size() - 1).left();
			if (head == null || tail == null) {
				return null;
			}
			return new CarGeometry(head, tail, car.getLength(), car.getWidth());
		} catch (Exception ignored) {
			return null;
		}
	}

	/**
	 * 转向架渲染位置（queueBogie 的 st initialTranslate）反查所属车厢：
	 * 在车辆各车厢的 bogie 世界坐标里找最近的一个，返回车厢号、车厢几何与
	 * “该 bogie → 车厢渲染中心”的局部偏移（用于把 bogie 的矩阵换算成车厢中心矩阵）。
	 * 找不到（位置差距过大/数据未就绪）返回 null。
	 */
	public static final class BogieCarMatch {
		public final int carNumber;
		public final int carCount;
		public final CarGeometry geometry;
		public final double offsetX;
		public final double offsetY;
		public final double offsetZ;

		BogieCarMatch(int carNumber, int carCount, CarGeometry geometry, double offsetX, double offsetY, double offsetZ) {
			this.carNumber = carNumber;
			this.carCount = carCount;
			this.geometry = geometry;
			this.offsetX = offsetX;
			this.offsetY = offsetY;
			this.offsetZ = offsetZ;
		}
	}

	public static BogieCarMatch s1mtr$matchBogieCar(VehicleExtension vehicle, double bogieX, double bogieY, double bogieZ) {
		if (vehicle == null) {
			return null;
		}
		try {
			ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
					vehicle.getVehicleCarsAndPositions();
			if (cars == null || cars.isEmpty()) {
				return null;
			}
			int bestCar = -1;
			double bestX = 0.0, bestY = 0.0, bestZ = 0.0;
			double bestDistSq = Double.MAX_VALUE;
			for (int i = 0; i < cars.size(); i++) {
				final ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>> entry = cars.get(i);
				if (entry == null) {
					continue;
				}
				final ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> positions = entry.right();
				if (positions == null) {
					continue;
				}
				for (int j = 0; j < positions.size(); j++) {
					final ObjectObjectImmutablePair<Vector, Vector> pair = positions.get(j);
					final Vector pos = pair == null ? null : pair.left();
					if (pos == null) {
						continue;
					}
					final double dx = pos.x() - bogieX;
					final double dy = pos.y() - bogieY;
					final double dz = pos.z() - bogieZ;
					final double distSq = dx * dx + dy * dy + dz * dz;
					if (distSq < bestDistSq) {
						bestDistSq = distSq;
						bestCar = i;
						bestX = pos.x();
						bestY = pos.y();
						bestZ = pos.z();
					}
				}
			}
			// 距离过远说明不是本车辆的转向架位置（或坐标口径不同）：宁可不剔也不乱配
			if (bestCar < 0 || bestDistSq > 36.0) {
				return null;
			}
			final CarGeometry geometry = s1mtr$getCarGeometry(vehicle, bestCar);
			if (geometry == null || geometry.head == null || geometry.tail == null) {
				return null;
			}
			final double centerX = (geometry.head.x() + geometry.tail.x()) * 0.5;
			final double centerY = (geometry.head.y() + geometry.tail.y()) * 0.5;
			final double centerZ = (geometry.head.z() + geometry.tail.z()) * 0.5;
			return new BogieCarMatch(bestCar, cars.size(), geometry,
					centerX - bestX, centerY - bestY, centerZ - bestZ);
		} catch (Throwable ignored) {
			return null;
		}
	}

	/**
	 * 玩家是否正乘坐指定列车。MTR 的乘坐状态由 {@link VehicleRidingMovement} 维护。
	 */
	public static boolean s1mtr$isRiding(VehicleExtension vehicle) {
		if (vehicle == null) {
			return false;
		}
		try {
			return VehicleRidingMovement.isRiding(vehicle.getId());
		} catch (Throwable ignored) {
			return false;
		}
	}

	/**
	 * 玩家在指定列车上所处的车厢号；未乘坐该列车返回 -1。
	 */
	public static int s1mtr$getRidingCarNumber(VehicleExtension vehicle) {
		if (vehicle == null) {
			return -1;
		}
		try {
			IntObjectImmutablePair<ObjectObjectImmutablePair<Vector3d, Double>> riding =
					VehicleRidingMovement.getRidingVehicleCarNumberAndOffset(vehicle.getId());
			return riding == null ? -1 : riding.leftInt();
		} catch (Throwable ignored) {
			return -1;
		}
	}

	/** 当前是否第一人称视角。 */
	public static boolean s1mtr$isFirstPerson() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.options == null) {
			return false;
		}
		try {
			return client.options.getPerspective() == Perspective.FIRST_PERSON;
		} catch (Throwable ignored) {
			return false;
		}
	}

	/**
	 * 取得车厢渲染锚点的世界坐标（+2Y）。
	 * <p>
	 * 非乘坐列车：直接读 {@code initialTranslate}（MTR 以世界坐标渲染）。
	 * 乘坐列车：MTR 为避免远距离精度问题改用相对相机偏移，{@code initialTranslate} 恒为 0，
	 * 因此退化为用 bogie 几何中点 +2Y 推导世界坐标（与 freeze 的 fallback 同口径）。
	 */
	public static double[] s1mtr$resolveWorldAnchor(
			StoredMatrixTransformations st, VehicleExtension vehicle, int carNumber,
			double initialX, double initialY, double initialZ
	) {
		if (st != null && st.useDefaultOffset) {
			return new double[]{initialX, initialY + 2.0, initialZ};
		}
		CarGeometry geometry = s1mtr$getCarGeometry(vehicle, carNumber);
		if (geometry == null || geometry.head == null || geometry.tail == null) {
			return null;
		}
		return new double[]{
				(geometry.head.x() + geometry.tail.x()) / 2.0,
				(geometry.head.y() + geometry.tail.y()) / 2.0 + 2.0,
				(geometry.head.z() + geometry.tail.z()) / 2.0
		};
	}

	/**
	 * 本地相机口径的单点遮挡判定（DDA 射线）。供调试叠加层在射线模式下着色：
	 * 高性能深度缓冲不可用时，红/绿分段与指示点三态必须仍按实际遮挡工作。
	 */
	public static boolean s1mtr$isPointOccludedLocal(double x, double y, double z) {
		final MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null || client.gameRenderer == null) {
			return false;
		}
		final Camera camera = ((top.s1metro.s1mtr.mixin.client.GameRendererAccessor) client.gameRenderer)
				.s1mtr$getCamera();
		if (camera == null) {
			return false;
		}
		// 只取遮挡，不套视锥：屏幕外但在射线视野外的点不应被误标为"被遮"
		final Vec3d camPos = camera.getPos();
		return s1mtr$traceRay(client.world, x, y, z, camPos.x, camPos.y, camPos.z).blocked;
	}

	/**
	 * 判断给定点是否被遮挡：从该点向摄像机的反向射线被不透明方块阻挡返回 true。
	 * 供剔除逻辑计算每个检查点的遮挡状态。
	 */
	public static boolean s1mtr$isPointOccluded(MinecraftClient client, Camera camera, Vec3d camPos,
												double x, double y, double z) {
		return !s1mtr$pointVisible(client, camera, camPos, x, y, z);
	}

	/**
	 * {@code /s1ray show} 专用：从任意视点（目标玩家眼睛）到世界点的纯 DDA 遮挡判定，
	 * 不做视锥判断（视锥由本地相机渲染，套在别的玩家视点上会误判）。
	 * <p>
	 * 高性能深度缓冲是本地相机渲染的，无法用于其他玩家视点，故 show 模式统一改用射线口径。
	 * 视点不可用（玩家已离开加载区块）时返回 false（视为可见），fail-open 不误导。
	 */
	public static boolean s1mtr$isOccludedFromEye(MinecraftClient client, Vec3d eye,
												  double x, double y, double z) {
		if (client == null || client.world == null || eye == null) {
			return false;
		}
		// 视点在方块内：射线末端必然落在相机所在方块，与 s1mtr$pointVisible 同口径跳过遮挡
		final BlockPos camBlock = BlockPos.ofFloored(eye.x, eye.y, eye.z);
		if (!client.world.getBlockState(camBlock).isAir()) {
			return false;
		}
		return s1mtr$traceRay(client.world, x, y, z, eye.x, eye.y, eye.z).blocked;
	}

	/**
	 * 判断指定车厢是否可见（应被渲染）。
	 * <p>
	 * 按档位生成检查点，任一检查点在视锥体内且未被不透明方块遮挡，则车厢可见。
	 */
	public static boolean isCarVisible(
			MinecraftClient client, Camera camera, Vec3d camPos,
			double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		if (client == null || camera == null || camPos == null) {
			return true;
		}

		// 先用整节车厢包围盒做视锥判定：检查点（尤其 1 档只有锚点上方中心点）可能因低头/
		// 抬头全部移出视锥，而车身仍有部分在屏幕内；逐点视锥会把整节车误判不可见并剔除。
		// 全档位统一口径：包围盒完全在视锥外才判不可见；相交时检查点只做遮挡判定（不再套视锥）。
		final double[][] boxCorners = DepthCullingService.s1mtr$getCarBoxCorners(
				cx, cy, cz, carLength, carWidth, headPos, tailPos);
		if (!s1mtr$boxInFrustum(camera, boxCorners)) {
			return false;
		}

		final ObjectArrayList<double[]> checkPoints = s1mtr$generateCheckPoints(
				cx, cy, cz, precision, carLength, carWidth, headPos, tailPos);
		final double carRadius = s1mtr$carRadius(carLength, carWidth);
		for (double[] p : checkPoints) {
			// 视锥已由整盒判定覆盖，这里只看遮挡（includeFrustum=false）
			if (s1mtr$pointVisible(client, camera, camPos, p[0], p[1], p[2], carRadius, false)) {
				return true;
			}
		}
		// 兜底确认：1 档只有车厢中心一个检查点，俯视/擦边角度下这条射线很容易先穿过
		// 站台顶棚、天桥、地形边缘等方块，而车厢侧面/端部明明还露在屏幕上。检查点全部被挡时
		// 再用包围盒角点复核（向中心收 10%，避免角点恰好贴着方块面被误挡），
		// 任一未被挡即视为可见——宁可漏剔，绝不误剔。
		for (double[] c : boxCorners) {
			final double px = cx + (c[0] - cx) * 0.9;
			final double py = cy + (c[1] - cy) * 0.9;
			final double pz = cz + (c[2] - cz) * 0.9;
			if (s1mtr$pointVisible(client, camera, camPos, px, py, pz, carRadius, false)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 世界坐标 AABB 是否与视锥相交（无角点数组重载，避免轨道段每帧每段分配对象）。
	 * 优先用当前帧真实视锥；拿不到视锥时回退旧圆锥近似（8 角任一点在圆锥内即 true）。
	 */
	private static boolean s1mtr$boxInFrustum(Camera camera,
											  double minX, double minY, double minZ,
											  double maxX, double maxY, double maxZ) {
		final Frustum frustum = s1mtr$currentFrustum();
		if (frustum != null) {
			final double eps = 0.05;
			return frustum.isVisible(new Box(
					minX - eps, minY - eps, minZ - eps,
					maxX + eps, maxY + eps, maxZ + eps));
		}
		for (int i = 0; i < 8; i++) {
			if (s1mtr$inFrustum(camera,
					(i & 1) == 0 ? minX : maxX,
					(i & 2) == 0 ? minY : maxY,
					(i & 4) == 0 ? minZ : maxZ, 0.0)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 世界坐标包围盒 8 角是否与视锥相交（保守：AABB 与视锥任一平面相交即 true）。
	 * 优先用当前帧真实视锥；拿不到视锥时回退旧圆锥近似（任一角点/中心在圆锥内即 true）。
	 */
	private static boolean s1mtr$boxInFrustum(Camera camera, double[][] corners) {
		if (corners == null || corners.length == 0) {
			return true;
		}
		double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
		double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
		for (double[] c : corners) {
			if (c[0] < minX) minX = c[0];
			if (c[1] < minY) minY = c[1];
			if (c[2] < minZ) minZ = c[2];
			if (c[0] > maxX) maxX = c[0];
			if (c[1] > maxY) maxY = c[1];
			if (c[2] > maxZ) maxZ = c[2];
		}
		return s1mtr$boxInFrustum(camera, minX, minY, minZ, maxX, maxY, maxZ);
	}

	/**
	 * 按档位生成检查点列表，供 {@link #isCarVisible} 和冻结射线复用。
	 * <p>
	 * MTR 提供的 bogie 坐标是转向架实际位置，位于车厢内部、距两端各有一段距离，
	 * 因此只用于确定车厢轴向；车厢端点必须按 {@code carLength} 从渲染锚点向两侧推算。
	 * 直接用转向架坐标当端点会漏掉车厢端部，玩家只看到车头/车尾时整节被剔除。
	 */
	public static ObjectArrayList<double[]> s1mtr$generateCheckPoints(
			double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		ObjectArrayList<double[]> checkPoints = new ObjectArrayList<>();
		// 1档：车厢中心（渲染锚点向上2格）
		checkPoints.add(new double[]{cx, cy, cz});

		if (precision < 2 || headPos == null || tailPos == null) {
			return checkPoints;
		}

		double hdx = tailPos.x() - headPos.x();
		double hdz = tailPos.z() - headPos.z();
		double hLen = Math.sqrt(hdx * hdx + hdz * hdz);
		if (hLen <= 0.0) {
			return checkPoints;
		}
		double ux = hdx / hLen;
		double uz = hdz / hLen;
		// 检查点总长减 0.5 格，两端各向内 0.25 格
		double halfLen = Math.max(0.0, carLength - CAR_LENGTH_INSET) / 2.0;
		double rx = -uz; // 水平右向量 = 前向 × 上方向
		double rz = ux;

		// 2档：车厢真实两端，按长度从渲染锚点推算（转向架在车厢内部，不能当端点）
		double hx = cx + ux * halfLen, hz = cz + uz * halfLen;
		double tx = cx - ux * halfLen, tz = cz - uz * halfLen;
		checkPoints.add(new double[]{hx, cy, hz});
		checkPoints.add(new double[]{tx, cy, tz});

		if (precision >= 3) {
			// 3档：每个端面 4 个角点（横向 ±1.25，高度 cy+1.5 / cy-1.0），共 8 个角点；
			// 端面中轴沿用 2 档的点，不再额外重复。
			addEndCorners(checkPoints, hx, cy, hz, rx, rz);
			addEndCorners(checkPoints, tx, cy, tz, rx, rz);
		}

		if (precision >= 4) {
			// 4档：沿车长的纵向中轴截面上放 4 个点（2×2），车长/高度都取中间 1/3 段两端。
			// 车长 ±halfLen/3（全长 ±1/6）、高度 ±DEFAULT_HEIGHT/6（车厢高 3 → ±0.5），横向在中轴。
			// 点贴近车厢几何中心：墙中间挖洞时视线能穿过洞看到车身，避免整节被误剔除。
			double along = halfLen / 3.0;
			double vertical = DEFAULT_HEIGHT / 6.0;
			checkPoints.add(new double[]{cx + ux * along, cy + vertical, cz + uz * along});
			checkPoints.add(new double[]{cx + ux * along, cy - vertical, cz + uz * along});
			checkPoints.add(new double[]{cx - ux * along, cy + vertical, cz - uz * along});
			checkPoints.add(new double[]{cx - ux * along, cy - vertical, cz - uz * along});
		}

		return checkPoints;
	}

	/**
	 * 对给定检查点列表执行可见性判断：任一点可见则返回 true。
	 */
	private static boolean s1mtr$anyPointVisible(
			MinecraftClient client, Camera camera, Vec3d camPos,
			ObjectArrayList<double[]> checkPoints, double carRadius
	) {
		for (double[] p : checkPoints) {
			if (s1mtr$pointVisible(client, camera, camPos, p[0], p[1], p[2], carRadius)) {
				return true;
			}
		}
		return false;
	}

	/** 在端面生成4个角点：横向 ±1.5、高度 cy+1.5 / cy-0.5。 */
	private static void addEndCorners(ObjectArrayList<double[]> result,
									 double x, double y, double z,
									 double rx, double rz) {
		double upperY = y + CORNER_UPPER_Y;
		double lowerY = y + CORNER_LOWER_Y;
		result.add(new double[]{x + rx * CORNER_LATERAL, upperY, z + rz * CORNER_LATERAL});
		result.add(new double[]{x - rx * CORNER_LATERAL, upperY, z - rz * CORNER_LATERAL});
		result.add(new double[]{x + rx * CORNER_LATERAL, lowerY, z + rz * CORNER_LATERAL});
		result.add(new double[]{x - rx * CORNER_LATERAL, lowerY, z - rz * CORNER_LATERAL});
	}

	/** 车厢包围球半径，作为视锥判定的角半径裕量来源。 */
	private static double s1mtr$carRadius(double carLength, double carWidth) {
		double halfLen = (carLength > 0.0 ? carLength : 0.0) / 2.0;
		double halfW = (carWidth > 0.0 ? carWidth : DEFAULT_WIDTH) / 2.0;
		double halfH = DEFAULT_HEIGHT / 2.0;
		return Math.sqrt(halfLen * halfLen + halfW * halfW + halfH * halfH);
	}

	/**
	 * 单个方块对射线的遮挡量（0 = 不遮挡，1 = 完全遮挡）。
	 * <ul>
	 *   <li>{@link S1mtrBlockTags#NO_RAY_OCCLUSION} 标签方块（MTR 屏蔽门/站牌等）：
	 *       不阻挡射线，零遮挡（0.0）</li>
	 *   <li>不透明方块：完全遮挡（1.0）</li>
	 *   <li>其余方块：按<b>轮廓形状</b>与射线做精确相交——射线从镂空缝隙穿过（石砖墙
	 *       格栅、卷帘门）或从薄模型旁掠过（MTR 轨道）时记 0.0；打在实体部分再按
	 *       <b>渲染层</b>分级：走 SOLID 实心层的记完全遮挡（1.0，快画质树叶、实心
	 *       非完整方块），走 cutout/translucent 透明纹理层的记半遮挡（0.5，玻璃、
	 *       慢画质树叶），两层即视为阻挡。</li>
	 * </ul>
	 */
	private static double s1mtr$blockOcclusion(ClientWorld world, BlockPos pos, BlockState state,
											 double x, double y, double z,
											 double dx, double dy, double dz,
											 double tEnter, double tExit) {
		if (state.isAir()) {
			return 0.0;
		}
		// MTR 屏蔽门/站牌等特殊方块：由标签标记，射线直接穿过，不参与遮挡。
		if (state.isIn(S1mtrBlockTags.NO_RAY_OCCLUSION)) {
			return 0.0;
		}
		if (state.isOpaque()) {
			return 1.0;
		}
		// 非不透明方块：轮廓形状与射线段精确相交判定
		VoxelShape shape = state.getOutlineShape(world, pos, ShapeContext.absent());
		if (shape.isEmpty()) {
			return 0.0;
		}
		for (Box box : shape.getBoundingBoxes()) {
			if (s1mtr$rayIntersectsBox(box, x, y, z, dx, dy, dz, tEnter, tExit)) {
				// 渲染层支持透明纹理（cutout/translucent）→ 半遮挡
				final RenderLayer layer = RenderLayers.getBlockLayer(state);
				if (layer == RenderLayer.getTranslucent()
						|| layer == RenderLayer.getCutout()
						|| layer == RenderLayer.getCutoutMipped()) {
					return 0.5;
				}
				// SOLID 实心层：再看贴图是否含透明像素（MTR 玻璃围栏、卷帘门等
				// 附属方块常走实心层但贴图镂空）——含则半遮挡，纯实心完全遮挡。
				return s1mtr$hasTransparentPixels(state) ? 0.5 : 1.0;
			}
		}
		return 0.0;
	}

	/** 贴图透明像素检测结果缓存（sprite id → 是否含透明像素），每个贴图只扫一次。 */
	private static final Map<Identifier, Boolean> spriteTransparencyCache = new HashMap<>();

	/** 空方向 + 六个面，用于收集方块模型全部 quad。 */
	private static final Direction[] ALL_MODEL_SIDES;

	static {
		final Direction[] sides = Direction.values();
		ALL_MODEL_SIDES = new Direction[sides.length + 1];
		ALL_MODEL_SIDES[0] = null;
		System.arraycopy(sides, 0, ALL_MODEL_SIDES, 1, sides.length);
	}

	/** 固定种子的随机源：getQuads 仅随机偏移类模型会用到，结果不影响透明判定。 */
	private static final net.minecraft.util.math.random.Random QUAD_RANDOM =
			net.minecraft.util.math.random.Random.create(42L);

	/**
	 * 检查方块模型全部 quad 的贴图是否含透明像素（alpha = 0）。
	 * 结果按 sprite 缓存；模型/贴图加载失败时按纯实心处理（false）。
	 */
	private static boolean s1mtr$hasTransparentPixels(BlockState state) {
		final BakedModel model;
		try {
			model = MinecraftClient.getInstance().getBlockRenderManager().getModels().getModel(state);
		} catch (RuntimeException e) {
			return false;
		}
		if (model == null) {
			return false;
		}
		for (Direction side : ALL_MODEL_SIDES) {
			final List<BakedQuad> quads;
			try {
				quads = model.getQuads(state, side, QUAD_RANDOM);
			} catch (RuntimeException e) {
				continue;
			}
			if (quads == null) {
				continue;
			}
			for (BakedQuad quad : quads) {
				final Sprite sprite = quad.getSprite();
				if (sprite == null || sprite.getContents() == null) {
					continue;
				}
				if (s1mtr$spriteHasTransparentPixels(sprite)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * 扫描 sprite 是否含透明像素。稀疏采样（最多约 64×64 个采样点），
	 * 覆盖整张贴图含动画帧；结果按贴图 id 缓存，每张只扫一次。
	 */
	private static boolean s1mtr$spriteHasTransparentPixels(Sprite sprite) {
		final SpriteContents contents = sprite.getContents();
		return spriteTransparencyCache.computeIfAbsent(contents.getId(), k -> {
			final int w = contents.getWidth();
			final int h = contents.getHeight();
			if (w <= 0 || h <= 0) {
				return false;
			}
			final int step = Math.max(1, Math.max(w, h) / 64);
			for (int y = 0; y < h; y += step) {
				for (int x = 0; x < w; x += step) {
					if (contents.isPixelTransparent(0, x, y)) {
						return true;
					}
				}
			}
			return false;
		});
	}

	/**
	 * 射线段与包围盒相交测试（slab 法）。
	 * 射线参数化 p(t) = (x + dx·t, y + dy·t, z + dz·t)，t ∈ [0,1]；
	 * 相交区间需与体素遍历窗口 [tEnter, tExit] 有重叠才算命中该方块。
	 */
	private static boolean s1mtr$rayIntersectsBox(Box box, double x, double y, double z,
												double dx, double dy, double dz,
												double tEnter, double tExit) {
		double t0 = 0.0, t1 = 1.0;
		if (dx != 0.0) {
			double ta = (box.minX - x) / dx;
			double tb = (box.maxX - x) / dx;
			if (ta > tb) { final double tmp = ta; ta = tb; tb = tmp; }
			t0 = Math.max(t0, ta);
			t1 = Math.min(t1, tb);
		} else if (x < box.minX || x > box.maxX) {
			return false;
		}
		if (dy != 0.0) {
			double ta = (box.minY - y) / dy;
			double tb = (box.maxY - y) / dy;
			if (ta > tb) { final double tmp = ta; ta = tb; tb = tmp; }
			t0 = Math.max(t0, ta);
			t1 = Math.min(t1, tb);
		} else if (y < box.minY || y > box.maxY) {
			return false;
		}
		if (dz != 0.0) {
			double ta = (box.minZ - z) / dz;
			double tb = (box.maxZ - z) / dz;
			if (ta > tb) { final double tmp = ta; ta = tb; tb = tmp; }
			t0 = Math.max(t0, ta);
			t1 = Math.min(t1, tb);
		} else if (z < box.minZ || z > box.maxZ) {
			return false;
		}
		return t0 <= t1 && t1 >= tEnter && t0 <= tExit;
	}

	/** 射线遮挡采样结果。 */
	private static final class RayOcclusion {
		final boolean blocked;
		final double endX, endY, endZ;
		final double accumulated;

		RayOcclusion(boolean blocked, double ex, double ey, double ez, double accumulated) {
			this.blocked = blocked;
			this.endX = ex;
			this.endY = ey;
			this.endZ = ez;
			this.accumulated = accumulated;
		}
	}

	/**
	 * 从检查点向相机追踪射线并累积方块遮挡量（DDA 体素精确遍历）。
	 * <p>
	 * 逐格访问射线实际穿过的每个方块（Amanatides & Woo 网格遍历），每个方块至多访问一次：
	 * <ul>
	 *   <li>任何距离都不漏检薄遮挡物（旧的均匀采样在远距离步长放大后会"穿过"1 格薄墙，
	 *       导致远处列车永不剔除）；</li>
	 *   <li>判定与采样点对齐无关，相机微移不会使命中状态随机翻转（消除擦边抖动根源）；</li>
	 *   <li>命中即提前返回，被遮挡射线的开销远小于全长遍历。</li>
	 * </ul>
	 */
	private static RayOcclusion s1mtr$traceRay(ClientWorld world,
											 double x, double y, double z,
											 double camX, double camY, double camZ) {
		double dx = camX - x;
		double dy = camY - y;
		double dz = camZ - z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (len <= 1e-9) {
			return new RayOcclusion(false, camX, camY, camZ, 0.0);
		}

		int bx = BlockPos.ofFloored(x, y, z).getX();
		int by = BlockPos.ofFloored(x, y, z).getY();
		int bz = BlockPos.ofFloored(x, y, z).getZ();
		// 跳过起点所在方块：装饰/轨道的检查点可能紧贴自身方块，若计入会被误判为遮挡。
		final int originX = bx, originY = by, originZ = bz;
		final int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
		final int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
		final int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);
		// t = 射线参数化比例（0=起点，1=相机）。tDelta = 跨越一格该轴所需的 t 增量；
		// tMax = 沿该轴到达下一个方块边界的 t。方向分量为 0 时该轴永不跨越（无穷）。
		final double tDeltaX = dx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dx);
		final double tDeltaY = dy == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dy);
		final double tDeltaZ = dz == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dz);
		double tMaxX = dx == 0 ? Double.POSITIVE_INFINITY
				: ((bx + (dx > 0 ? 1 : 0)) - x) / dx;
		double tMaxY = dy == 0 ? Double.POSITIVE_INFINITY
				: ((by + (dy > 0 ? 1 : 0)) - y) / dy;
		double tMaxZ = dz == 0 ? Double.POSITIVE_INFINITY
				: ((bz + (dz > 0 ? 1 : 0)) - z) / dz;

		double accumulated = 0.0;
		// 超长射线的硬上限：超过视为可见（fail-open），避免极端距离吃满帧预算。
		int visited = 0;
		while (true) {
			double t;
			if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
				t = tMaxX;
				bx += stepX;
				tMaxX += tDeltaX;
			} else if (tMaxY <= tMaxZ) {
				t = tMaxY;
				by += stepY;
				tMaxY += tDeltaY;
			} else {
				t = tMaxZ;
				bz += stepZ;
				tMaxZ += tDeltaZ;
			}
			if (t > 1.0 || ++visited > MAX_RAY_BLOCKS) {
				break;
			}
			if (bx == originX && by == originY && bz == originZ) {
				continue;
			}
			// 本方块的体素遍历窗口：进入边界 t ~ 离开边界（下一个最小跨界 t，截断到 1）
			final double tEnter = t;
			final double tExit = Math.min(1.0, Math.min(tMaxX, Math.min(tMaxY, tMaxZ)));
			double occ = s1mtr$blockOcclusion(
					world, BlockPos.ofFloored(bx, by, bz),
					world.getBlockState(BlockPos.ofFloored(bx, by, bz)),
					x, y, z, dx, dy, dz, tEnter, tExit);
			if (occ <= 0.0) {
				continue;
			}
			accumulated += occ;
			if (accumulated >= 1.0) {
				// 挡在进入该方块的交界处（射线参数 t），即遮挡终点
				return new RayOcclusion(true, x + dx * t, y + dy * t, z + dz * t, 1.0);
			}
		}
		return new RayOcclusion(false, camX, camY, camZ, Math.min(1.0, accumulated));
	}

	/**
	 * 判断给定点是否可见：在视锥体内且从该点向摄像机的反向射线未被不透明方块阻挡。
	 */
	private static boolean s1mtr$pointVisible(MinecraftClient client, Camera camera, Vec3d camPos,
											  double x, double y, double z) {
		return s1mtr$pointVisible(client, camera, camPos, x, y, z, 0.0, true);
	}

	private static boolean s1mtr$pointVisible(MinecraftClient client, Camera camera, Vec3d camPos,
											  double x, double y, double z, double carRadius) {
		return s1mtr$pointVisible(client, camera, camPos, x, y, z, carRadius, true);
	}

	private static boolean s1mtr$pointVisible(MinecraftClient client, Camera camera, Vec3d camPos,
											  double x, double y, double z, double carRadius, boolean includeFrustum) {
		if (includeFrustum && !s1mtr$inFrustum(camera, x, y, z, carRadius)) {
			return false;
		}

		// 摄像头处于方块内部时，射线末端必然落在相机所在方块，
		// 遮挡判定会把视野内的列车误剔除。此时只保留视锥体剔除，跳过遮挡。
		if (client.world != null) {
			BlockPos camBlock = BlockPos.ofFloored(camPos.x, camPos.y, camPos.z);
			if (!client.world.getBlockState(camBlock).isAir()) {
				return true;
			}
		}

		double dx = camPos.x - x;
		double dy = camPos.y - y;
		double dz = camPos.z - z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);

		if (len <= 0.0) {
			return true;
		}

		if (len > Math.sqrt(CULL_DIST_SQ)) {
			return false;
		}

		// 有本帧深度缓冲时优先用深度判定：它与灰度深度图、实际渲染出的地形是同一份数据，
		// 而 DDA 射线只认方块碰撞形状——月台边、屏蔽门标记、无渲染的纯碰撞方块都会被当成遮挡，
		// 表现为"深度图上明明没东西，判定却剔除"（本轮用户对照灰度图发现的意外剔除）。
		final DepthCullingService depth = DepthCullingService.get();
		if (s1mtr$depthDecisionUsable(depth, camPos)) {
			return !depth.s1mtr$pointOccludedWorld(x, y, z);
		}

		RayOcclusion occ = s1mtr$traceRay(client.world,
				x, y, z, camPos.x, camPos.y, camPos.z);
		return !occ.blocked;
	}

	/**
	 * 当前帧能否用深度缓冲判定遮挡：需要深度就绪、且投影视点就是本地相机
	 * （show 模式看的是目标玩家视点，深度缓冲仍是本地视角，不能用）。
	 */
	private static boolean s1mtr$depthDecisionUsable(DepthCullingService depth, Vec3d camPos) {
		// 注意：不再要求 getWireEye() 与 camPos 完全重合（1e-4）。体积判定 s1mtr$testWorldBoxVisible
		// 内部用的是本帧深度相机 camX/Y/Z，与传入的 camPos 无关；旧检查在相机微动/视点切换的那一帧
		// 会让判定整体退回射线，而调试 occ 仍走深度 → 出现"occ=1.00 却不剔除"的不一致（用户截图）。
		return depth != null && depth.s1mtr$hasDepth() && depth.s1mtr$getTargetEye() == null;
	}

	/**
	 * 视锥判定：优先使用游戏当前帧的真实 {@link Frustum}，按其 AABB 判定口径检查
	 * 以检查点为中心、半径 carRadius 的包围盒。
	 * <p>
	 * 这样与区块/实体的视锥剔除完全一致：宽屏下水平半 FOV 大于垂直半 FOV，
	 * 旧实现只用「垂直半 FOV + 固定裕量」的圆锥近似，屏幕左右边缘仍可见的列车会被提前剔除。
	 * 仅在拿不到视锥（首帧或非渲染线程）时回退到圆锥近似。
	 */
	static boolean s1mtr$inFrustum(Camera camera, double x, double y, double z, double carRadius) {
		Frustum frustum = s1mtr$currentFrustum();
		if (frustum != null) {
			// 真实视锥按屏幕边缘精确裁切，车厢几何由多个检查点覆盖；
			// 不能再按整节车厢半径膨胀每个点，否则 AABB 几乎总是与视锥相交，剔除永远不触发。
			// 仅保留 0.05 格补偿浮点误差。
			double r = 0.05;
			// Frustum 的 setPosition 已设为相机位置，isVisible(Box) 直接接收世界坐标。
			return frustum.isVisible(new Box(x - r, y - r, z - r, x + r, y + r, z + r));
		}

		Vec3d camPos = camera.getPos();
		double dx = x - camPos.x;
		double dy = y - camPos.y;
		double dz = z - camPos.z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (len <= 0.0) {
			return true;
		}

		float yaw = camera.getYaw();
		float pitch = camera.getPitch();

		double dirX = -Math.sin(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch));
		double dirY = -Math.sin(Math.toRadians(pitch));
		double dirZ = Math.cos(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch));

		double cosAngle = (dirX * dx + dirY * dy + dirZ * dz) / len;

		double angularMargin = Math.toDegrees(Math.atan2(carRadius, len));
		double halfFov = Math.min(MAX_HALF_FOV_DEG,
				clientFovDeg() / 2.0 + FRUSTUM_MARGIN_DEG + angularMargin);
		return cosAngle >= Math.cos(Math.toRadians(halfFov));
	}

	/** 取当前帧视锥；不可用时返回 null，调用方回退到圆锥近似。 */
	private static Frustum s1mtr$currentFrustum() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.worldRenderer == null) {
			return null;
		}
		try {
			return ((top.s1metro.s1mtr.mixin.client.WorldRendererAccessor) client.worldRenderer).s1mtr$getFrustum();
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** 读取客户端 FOV 设置（度）；读取失败时回退默认 70°。 */
	private static double clientFovDeg() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.options == null) {
			return DEFAULT_HALF_FOV_DEG * 2.0;
		}
		try {
			Integer fov = client.options.getFov().getValue();
			if (fov != null && fov >= 30 && fov <= 110) {
				return fov;
			}
		} catch (Throwable ignored) {
		}
		return DEFAULT_HALF_FOV_DEG * 2.0;
	}

	private static final class Holder {
		private static final TrainCullingService INSTANCE = new TrainCullingService();
	}
}
