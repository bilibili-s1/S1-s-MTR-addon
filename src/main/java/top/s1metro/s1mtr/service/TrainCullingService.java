package top.s1metro.s1mtr.service;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.data.VehicleExtension;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于 MTR 内部位置计算算法的列车遮挡服务。
 * <p>
 * 射线起点为计算原点：车厢中心世界坐标向上偏移 2 个方块。
 * 按精度档位（1-4）生成检查点，对每个检查点做视锥体检查 + 朝摄像机的射线遮挡采样，
 * 任一检查点可见则该车厢可见，否则剔除。
 * <p>
 * 档位定义：
 * <ul>
 *   <li>1档：仅计算原点（中心+Y偏移2）朝摄像机发射一根射线</li>
 *   <li>2档：额外检查头部和尾部 bogie 位置</li>
 *   <li>3档：头部和尾部各取模型四个角上的4个点（共8个角点）</li>
 *   <li>4档：在3档8个角点之外，模型中均匀额外再取8个检查点，用于中央开孔墙剔除</li>
 * </ul>
 */
public final class TrainCullingService {

	private static final double CULL_DIST_SQ = 25000000.0;
	private static final double FRUSTUM_COS = Math.cos(Math.toRadians(35.0));
	private static final double DEFAULT_HEIGHT = 3.0;

	/** 当前帧正在被渲染的列车，供 /getcarpos 命令查询。 */
	private final Map<Long, VehicleExtension> renderedVehicles = new java.util.HashMap<>();

	/** 调试模式下冻结的线段：每条为 [x1, y1, z1, x2, y2, z2, color]，color: 0=白(无阻挡),1=黄(部分阻挡),2=红(完全阻挡)。 */
	private final List<double[]> freezeLines = new ArrayList<>();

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

	/** 清空缓存，每帧开始时调用。 */
	public void clear() {
		renderedVehicles.clear();
	}

	/* ===== 调试线段（/s1ray freeze / clean） ===== */

	/** 添加一条调试线段（检查点 -> 摄像机位置），color: 0=白(无阻挡),1=黄(部分阻挡),2=红(完全阻挡)。 */
	public void s1mtr$addFreezeLine(double x1, double y1, double z1, double x2, double y2, double z2, int color) {
		freezeLines.add(new double[]{x1, y1, z1, x2, y2, z2, color});
	}

	/** 清除所有冻结的调试线段。 */
	public void s1mtr$clearFreezeLines() {
		freezeLines.clear();
	}

	/** 获取所有冻结的调试线段（每条 [x1,y1,z1,x2,y2,z2,color]）。 */
	public List<double[]> s1mtr$getFreezeLines() {
		return freezeLines;
	}

	/**
	 * 判断给定点是否被遮挡：从该点向摄像机的反向射线被不透明方块阻挡返回 true。
	 * 供调试命令计算每个检查点的遮挡状态。
	 */
	public static boolean s1mtr$isPointOccluded(MinecraftClient client, Camera camera, Vec3d camPos,
												double x, double y, double z) {
		if (!s1mtr$inFrustum(camera, x - camPos.x, y - camPos.y, z - camPos.z)) {
			return true;
		}

		double dx = camPos.x - x;
		double dy = camPos.y - y;
		double dz = camPos.z - z;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);

		if (len <= 0.0) {
			return false;
		}

		if (len > Math.sqrt(CULL_DIST_SQ)) {
			return true;
		}

		int steps = Math.max(1, (int) (len / 0.5));
		double stepX = dx / steps;
		double stepY = dy / steps;
		double stepZ = dz / steps;

		for (int i = 1; i < steps; i++) {
			double sx = x + stepX * i;
			double sy = y + stepY * i;
			double sz = z + stepZ * i;
			BlockPos pos = BlockPos.ofFloored(sx, sy, sz);
			if (client.world.getBlockState(pos).isOpaque()) {
				return true;
			}
		}

		return false;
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

		return s1mtr$anyPointVisible(client, camera, camPos,
				s1mtr$generateCheckPoints(cx, cy, cz, precision, carLength, carWidth, headPos, tailPos));
	}

	/**
	 * 按档位生成检查点列表，供 {@link #isCarVisible} 和调试命令复用。
	 */
	public static ObjectArrayList<double[]> s1mtr$generateCheckPoints(
			double cx, double cy, double cz,
			int precision, double carLength, double carWidth,
			Vector headPos, Vector tailPos
	) {
		double height = DEFAULT_HEIGHT;
		ObjectArrayList<double[]> checkPoints = new ObjectArrayList<>();
		checkPoints.add(new double[]{cx, cy, cz}); // 1档：计算原点（中心 + Y偏移2）

		if (precision >= 2 && headPos != null && tailPos != null) {
			checkPoints.add(new double[]{headPos.x(), headPos.y(), headPos.z()});
			checkPoints.add(new double[]{tailPos.x(), tailPos.y(), tailPos.z()});
		}

		if (precision >= 3 && headPos != null && tailPos != null) {
			addCornerPoints(checkPoints, headPos.x(), headPos.y(), headPos.z(),
					tailPos.x(), tailPos.y(), tailPos.z(), carWidth, height);
			addCornerPoints(checkPoints, tailPos.x(), tailPos.y(), tailPos.z(),
					headPos.x(), headPos.y(), headPos.z(), carWidth, height);
		}

		if (precision >= 4 && headPos != null && tailPos != null) {
			addCornerPoints(checkPoints, headPos.x(), headPos.y(), headPos.z(),
					tailPos.x(), tailPos.y(), tailPos.z(), carWidth, height);
			addCornerPoints(checkPoints, tailPos.x(), tailPos.y(), tailPos.z(),
					headPos.x(), headPos.y(), headPos.z(), carWidth, height);
			addUniformPoints(checkPoints, cx, cy, cz,
					headPos.x(), headPos.y(), headPos.z(),
					tailPos.x(), tailPos.y(), tailPos.z(),
					carLength, carWidth, height);
		}

		return checkPoints;
	}

	/**
	 * 对给定检查点列表执行可见性判断：任一点可见则返回 true。
	 */
	private static boolean s1mtr$anyPointVisible(
			MinecraftClient client, Camera camera, Vec3d camPos,
			ObjectArrayList<double[]> checkPoints
	) {
		for (double[] p : checkPoints) {
			if (s1mtr$pointVisible(client, camera, camPos, p[0], p[1], p[2])) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 在给定中心点处生成4个角点：沿车厢轴线方向的两端分别向左右（宽度）和上下（高度）偏移。
	 * {@code centerX,Y,Z} 是当前端点中心，{@code otherX,Y,Z} 是另一端点，用于计算轴线方向。
	 */
	private static void addCornerPoints(ObjectArrayList<double[]> result,
										double centerX, double centerY, double centerZ,
										double otherX, double otherY, double otherZ,
										double width, double height) {
		double dirX = otherX - centerX;
		double dirY = otherY - centerY;
		double dirZ = otherZ - centerZ;
		double dirLen = Math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
		if (dirLen <= 0.0) {
			return;
		}

		double ux = dirX / dirLen;
		double uy = dirY / dirLen;
		double uz = dirZ / dirLen;

		// 右方向 = 轴线方向 × 上方向(0,1,0)，即水平垂直于轴线
		double rx = -uz;
		double ry = 0.0;
		double rz = ux;
		double rLen = Math.sqrt(rx * rx + rz * rz);
		if (rLen > 0.0) {
			rx /= rLen;
			rz /= rLen;
		}

		double halfW = width / 2.0;
		double halfH = height / 2.0;

		// 4个角：±right * halfW ± up * halfH
		result.add(new double[]{centerX + rx * halfW, centerY + halfH, centerZ + rz * halfW});
		result.add(new double[]{centerX + rx * halfW, centerY - halfH, centerZ + rz * halfW});
		result.add(new double[]{centerX - rx * halfW, centerY + halfH, centerZ - rz * halfW});
		result.add(new double[]{centerX - rx * halfW, centerY - halfH, centerZ - rz * halfW});
	}

	/**
	 * 生成8个均匀分布的额外检查点，用于4档中央开孔墙剔除。
	 * 在车厢轴线上取4个位置（±L/4, ±L/8），每个位置上下各偏移 height/4。
	 */
	private static void addUniformPoints(ObjectArrayList<double[]> result,
										 double cx, double cy, double cz,
										 double hx, double hy, double hz,
										 double tx, double ty, double tz,
										 double carLength, double width, double height) {
		double dirX = tx - hx;
		double dirY = ty - hy;
		double dirZ = tz - hz;
		double dirLen = Math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
		if (dirLen <= 0.0) {
			return;
		}

		double ux = dirX / dirLen;
		double uy = dirY / dirLen;
		double uz = dirZ / dirLen;

		double quarterLen = carLength / 4.0;
		double eighthLen = carLength / 8.0;
		double[] offsets = {-quarterLen, -eighthLen, eighthLen, quarterLen};
		double quarterH = height / 4.0;

		for (double off : offsets) {
			double px = cx + ux * off;
			double py = cy + uy * off;
			double pz = cz + uz * off;
			result.add(new double[]{px, py + quarterH, pz});
			result.add(new double[]{px, py - quarterH, pz});
		}
	}

	/**
	 * 判断给定点是否可见：在视锥体内且从该点向摄像机的反向射线未被不透明方块阻挡。
	 */
	private static boolean s1mtr$pointVisible(MinecraftClient client, Camera camera, Vec3d camPos,
											  double x, double y, double z) {
		if (!s1mtr$inFrustum(camera, x - camPos.x, y - camPos.y, z - camPos.z)) {
			return false;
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

		int steps = Math.max(1, (int) (len / 0.5));
		double stepX = dx / steps;
		double stepY = dy / steps;
		double stepZ = dz / steps;

		for (int i = 1; i < steps; i++) {
			double sx = x + stepX * i;
			double sy = y + stepY * i;
			double sz = z + stepZ * i;
			BlockPos pos = BlockPos.ofFloored(sx, sy, sz);
			if (client.world.getBlockState(pos).isOpaque()) {
				return false;
			}
		}

		return true;
	}

	private static boolean s1mtr$inFrustum(Camera camera, double dx, double dy, double dz) {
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

		return cosAngle >= FRUSTUM_COS;
	}

	private static final class Holder {
		private static final TrainCullingService INSTANCE = new TrainCullingService();
	}
}
