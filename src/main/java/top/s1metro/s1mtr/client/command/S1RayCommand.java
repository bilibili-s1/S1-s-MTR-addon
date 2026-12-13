package top.s1metro.s1mtr.client.command;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TrainCullingService;

/**
 * /s1ray 调试命令：仅在 {@link S1mtrConfig#debugMode()} 开启时注册，平时命令不存在。
 * <ul>
 *   <li>/s1ray freeze：冻结当前所有车厢几何与相机视点，可视化剔除检查点射线。</li>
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

						client.player.sendMessage(Text.literal(
								"§a已冻结 " + total + " 节车厢（青色线框球标记车头前方；射线截断于阻挡处，改配置/方块更新自动重算，/s1ray clean 清除）"
						), false);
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
						TrainCullingService.get().s1mtr$clearFreeze();
						client.player.sendMessage(Text.literal("§a已清除所有调试射线"), false);
						return 1;
					})));
		});
	}
}
