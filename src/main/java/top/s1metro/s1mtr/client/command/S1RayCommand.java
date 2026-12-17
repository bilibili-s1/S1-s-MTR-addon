package top.s1metro.s1mtr.client.command;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;
import top.s1metro.s1mtr.service.DebugViewpointService;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * /s1ray 调试命令：仅在 {@link S1mtrConfig#debugMode()} 开启时注册，平时命令不存在。
 * <ul>
 *   <li>/s1ray freeze：冻结当前所有车厢几何与相机视点，可视化剔除检查点射线。</li>
 *   <li>/s1ray show {PlayerName}：以指定玩家为视点渲染调试线框/射线（双方需互在加载区块内）。</li>
 *   <li>/s1ray show：恢复本地视点。</li>
 *   <li>/s1ray clean：清除所有已冻结的调试射线。</li>
 * </ul>
 * <p>
 * 射线从检查点射向冻结的相机视点，截断在首个不透明方块处；白色=无阻挡，红色=被阻挡。
 * 检查点按当前配置精度动态生成，方块更新时射线实时重算，无需重复执行 freeze。
 */
public class S1RayCommand {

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

						// 冻结车厢检查点与相机视点；会先清除上一次 freeze 的所有射线与订阅
						int total = TrainCullingService.get().s1mtr$freeze(client, camPos);
						if (total == 0) {
							client.player.sendMessage(Text.literal("§c附近未检测到列车"), false);
							return 0;
						}

						String hint = S1mtrConfig.trainCullingHighPerf()
								? "§a已冻结 " + total + " 节车厢（深度模式：绿框=车厢包围盒，黄箭头=朝向，品红方块=发命令时相机位置；/s1ray clean 清除）"
								: "§a已冻结 " + total + " 节车厢（青色线框球标记车头前方；射线截断于阻挡处，改配置/方块更新自动重算，/s1ray clean 清除）";
						client.player.sendMessage(Text.literal(hint), false);
						return 1;
					}))
				.then(ClientCommandManager.literal("show")
						.executes(context -> {
							MinecraftClient client = MinecraftClient.getInstance();
							if (client == null || client.player == null) {
								return 0;
							}
							if (!S1mtrConfig.debugMode()) {
								client.player.sendMessage(Text.literal("§c调试模式未开启"), false);
								return 0;
							}
							DebugViewpointService.get().s1mtr$clear();
							client.player.sendMessage(Text.literal("§a已恢复本地视点"), false);
							return 1;
						})
						.then(ClientCommandManager.argument("player", StringArgumentType.greedyString())
								.executes(context -> {
									MinecraftClient client = MinecraftClient.getInstance();
									if (client == null || client.player == null || client.world == null) {
										return 0;
									}
									if (!S1mtrConfig.debugMode()) {
										client.player.sendMessage(Text.literal("§c调试模式未开启"), false);
										return 0;
									}
									final String name = StringArgumentType.getString(context, "player").trim();
									final DebugViewpointService vp = DebugViewpointService.get();
									vp.s1mtr$setTarget(name);
									final Vec3d eye = vp.s1mtr$eyePos(client);
									if (eye == null) {
										vp.s1mtr$clear();
										client.player.sendMessage(Text.literal(
												"§c未找到玩家 " + name + "：需双方互在加载区块内（客户端已同步该玩家实体）"), false);
										return 0;
									}

									// 以目标玩家眼位作为射线终点冻结车厢几何，使射线/线框按该玩家视点显示
									final int total = TrainCullingService.get().s1mtr$freeze(client, eye);
									final String hint = total == 0
											? "§a视点已切到玩家 " + name + "（附近无车厢可冻结射线）"
											: "§a视点已切到玩家 " + name + "，冻结 " + total + " 节车厢（线框/射线按该玩家视角渲染）";
									client.player.sendMessage(Text.literal(hint), false);
									return 1;
								})))
				.then(ClientCommandManager.literal("clean").executes(context -> {
					MinecraftClient client = MinecraftClient.getInstance();
					if (client == null || client.player == null) {
						return 0;
					}
					if (!S1mtrConfig.debugMode()) {
						client.player.sendMessage(Text.literal("§c调试模式未开启"), false);
						return 0;
					}
					DebugViewpointService.get().s1mtr$clear();
					TrainCullingService.get().s1mtr$clearFreeze();
					client.player.sendMessage(Text.literal("§a已清除调试射线并恢复本地视点"), false);
					return 1;
				})));
		});
	}
}
