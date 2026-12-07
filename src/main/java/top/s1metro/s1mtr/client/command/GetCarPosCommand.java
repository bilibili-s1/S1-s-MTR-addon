package top.s1metro.s1mtr.client.command;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import org.mtr.core.data.VehicleCar;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mod.data.VehicleExtension;
import top.s1metro.s1mtr.service.TrainCullingService;

import java.util.Map;

/**
 * /getcarpos 命令：获取最近一辆列车的计算原点（第一辆车厢中心世界坐标向上2个方块）及朝向。
 * 列车不是 Minecraft 实体，位置通过 MTR 内部的
 * {@link VehicleExtension#getVehicleCarsAndPositions()} 计算得出。
 */
public class GetCarPosCommand {

	public static void register() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
			dispatcher.register(ClientCommandManager.literal("getcarpos").executes(context -> {
				MinecraftClient client = MinecraftClient.getInstance();
				if (client == null || client.world == null || client.player == null) {
					client.player.sendMessage(Text.literal("§c无法获取客户端实例"), false);
					return 0;
				}

				Map<Long, VehicleExtension> vehicles = TrainCullingService.get().s1mtr$getRenderedVehicles();
				if (vehicles.isEmpty()) {
					client.player.sendMessage(Text.literal("§c附近未检测到正在渲染的列车，请先将视野对准列车"), false);
					return 0;
				}

				var playerPos = client.player.getPos();
				VehicleExtension nearest = null;
				double nearestDistSq = Double.MAX_VALUE;
				double[] nearestOrigin = null;
				double[] nearestDir = null;

				for (VehicleExtension vehicle : vehicles.values()) {
					try {
						ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>> cars =
								vehicle.getVehicleCarsAndPositions();
						if (cars == null || cars.isEmpty()) {
							continue;
						}

						ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> positions = cars.get(0).right();
						if (positions == null || positions.isEmpty()) {
							continue;
						}

						Vector first = positions.get(0).left();
						Vector last = positions.get(positions.size() - 1).left();
						if (first == null || last == null) {
							continue;
						}

						double cx = (first.x() + last.x()) / 2.0;
						double cy = (first.y() + last.y()) / 2.0 + 2.0; // 计算原点向上 2 个方块
						double cz = (first.z() + last.z()) / 2.0;

						// 朝向：从头部 bogie 指向尾部 bogie 的方向（水平投影，单位向量）
						double dirX = last.x() - first.x();
						double dirY = last.y() - first.y();
						double dirZ = last.z() - first.z();
						double horizLen = Math.sqrt(dirX * dirX + dirZ * dirZ);
						if (horizLen > 0.0) {
							dirX /= horizLen;
							dirZ /= horizLen;
							dirY = 0.0;
						} else {
							dirX = 0.0;
							dirZ = 0.0;
						}

						double dx = cx - playerPos.x;
						double dy = cy - playerPos.y;
						double dz = cz - playerPos.z;
						double distSq = dx * dx + dy * dy + dz * dz;

						if (distSq < nearestDistSq) {
							nearestDistSq = distSq;
							nearest = vehicle;
							nearestOrigin = new double[]{cx, cy, cz};
							nearestDir = new double[]{dirX, dirZ};
						}
					} catch (Exception ignored) {
					}
				}

				if (nearest == null || nearestOrigin == null) {
					client.player.sendMessage(Text.literal("§c无法解析列车车厢位置"), false);
					return 0;
				}

				// 将方向向量转换为航向角（度，0=正北/Z+, 90=正东/X+, 顺时针）
				double yaw = Math.toDegrees(Math.atan2(nearestDir[0], nearestDir[1]));
				while (yaw < 0) yaw += 360;

				String msg = String.format(
						"§a最近列车 §7(ID=%d, 类型=%s) §a原点: §fX=%.2f, Y=%.2f, Z=%.2f §7| §a朝向: §f%.0f° §7(距离 %.1f 方块)",
						nearest.getId(),
						nearest.getHexId(),
						nearestOrigin[0], nearestOrigin[1], nearestOrigin[2],
						yaw,
						Math.sqrt(nearestDistSq)
				);
				client.player.sendMessage(Text.literal(msg), false);
				return 1;
			}));
		});
	}
}
