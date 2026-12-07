package top.s1metro.s1mtr.client.command;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.core.data.VehicleCar;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectObjectImmutablePair;
import org.mtr.mod.data.VehicleExtension;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * /s1ray 调试命令：仅在 {@link S1mtrConfig#debugMode()} 开启时有效。
 * <ul>
 *   <li>/s1ray freeze：将当前所有车厢剔除检查点与摄像机位置之间连线冻结，用于可视化射线。</li>
 *   <li>/s1ray clean：清除所有已冻结的调试线段。</li>
 * </ul>
 * <p>
 * 线段颜色按该车厢整体遮挡状态：白色=完全无阻挡，黄色=部分阻挡，红色=完全阻挡。
 * <p>
 * 直接从 {@link MinecraftClientData#getInstance().vehicles} 获取所有车辆，不依赖渲染管线时序。
 */
public class S1RayCommand {

	/** 颜色常量：0=白(无阻挡),1=黄(部分阻挡),2=红(完全阻挡)。 */
	private static final int COLOR_NONE = 0;
	private static final int COLOR_PARTIAL = 1;
	private static final int COLOR_FULL = 2;

	public static void register() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
			dispatcher.register(ClientCommandManager.literal("s1ray")
					.then(ClientCommandManager.literal("freeze").executes(context -> {
						MinecraftClient client = MinecraftClient.getInstance();
						if (client == null || client.world == null || client.player == null) {
							client.player.sendMessage(Text.literal("§c无法获取客户端实例"), false);
							return 0;
						}

						if (!S1mtrConfig.debugMode()) {
							client.player.sendMessage(Text.literal("§c调试模式未开启，/s1ray freeze 可能不会显示任何线段。请在 config/s1mtr/config.json 中设置 debugMode=true 后重启游戏，或在 IDE Debug 模式下启动自动开启。"), false);
						}

						Camera camera = client.gameRenderer.getCamera();
						if (camera == null) {
							client.player.sendMessage(Text.literal("§c无法获取摄像机"), false);
							return 0;
						}
						Vec3d camPos = camera.getPos();

						int precision = S1mtrConfig.trainCullingPrecision();

						// 直接从 MinecraftClientData 获取所有车辆，不依赖渲染管线时序
						java.util.Iterator<VehicleExtension> it = MinecraftClientData.getInstance().vehicles.iterator();
						if (!it.hasNext()) {
							client.player.sendMessage(Text.literal("§c附近未检测到任何列车"), false);
							return 0;
						}

						System.out.println("[DEBUG] S1RayCommand.freeze: vehicles found, generating lines");

						int lineCount = 0;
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
									if (car == null) {
										continue;
									}
									ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>> positions = carEntry.right();
									if (positions == null || positions.isEmpty()) {
										continue;
									}
									Vector headPos = positions.get(0).left();
									Vector tailPos = positions.get(positions.size() - 1).left();
									if (headPos == null || tailPos == null) {
										continue;
									}

									// 车厢中心位置（头尾中点）
									double cx = (headPos.x() + tailPos.x()) / 2.0;
									double cy = (headPos.y() + tailPos.y()) / 2.0 + 2.0;
									double cz = (headPos.z() + tailPos.z()) / 2.0;

									double carLength = car.getLength();
									double carWidth = car.getWidth();

									ObjectArrayList<double[]> checkPoints =
											TrainCullingService.s1mtr$generateCheckPoints(cx, cy, cz, precision, carLength, carWidth, headPos, tailPos);

									// 统计该车厢各检查点的遮挡情况
									int visibleCount = 0;
									int occludedCount = 0;
									for (double[] p : checkPoints) {
										if (TrainCullingService.s1mtr$isPointOccluded(client, camera, camPos, p[0], p[1], p[2])) {
											occludedCount++;
										} else {
											visibleCount++;
										}
									}

									// 按车厢整体遮挡状态确定线段颜色
									int color;
									if (occludedCount == 0) {
										color = COLOR_NONE; // 白色：完全无阻挡
									} else if (visibleCount == 0) {
										color = COLOR_FULL; // 红色：完全阻挡
									} else {
										color = COLOR_PARTIAL; // 黄色：部分阻挡
									}

									// 为每个检查点生成从检查点到摄像机位置的线段
									for (double[] p : checkPoints) {
										TrainCullingService.get().s1mtr$addFreezeLine(
												p[0], p[1], p[2],
												camPos.x, camPos.y, camPos.z,
												color
										);
										lineCount++;
									}
								}
							} catch (Exception ignored) {
							}
						}

						client.player.sendMessage(Text.literal("§a已冻结 " + lineCount + " 条检查点射线（/s1ray clean 清除）"), false);
						System.out.println("[DEBUG] S1RayCommand.freeze: generated " + lineCount + " freeze lines");
						return 1;
					}))
					.then(ClientCommandManager.literal("clean").executes(context -> {
						MinecraftClient client = MinecraftClient.getInstance();
						if (client == null || client.player == null) {
							return 0;
						}
						if (!S1mtrConfig.debugMode()) {
							client.player.sendMessage(Text.literal("§c调试模式未开启"), false);
							return 0;
						}
						TrainCullingService.get().s1mtr$clearFreezeLines();
						client.player.sendMessage(Text.literal("§a已清除所有调试线段"), false);
						return 1;
					})));
		});
	}
}
