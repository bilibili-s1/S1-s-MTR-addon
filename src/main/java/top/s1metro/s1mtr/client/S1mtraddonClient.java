package top.s1metro.s1mtr.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.text.Text;
import org.mtr.mapping.holder.Identifier;
import org.mtr.mapping.registry.RegistryClient;
import top.s1metro.s1mtr.S1mtraddon;
import top.s1metro.s1mtr.client.command.GetCarPosCommand;
import top.s1metro.s1mtr.client.command.S1RayCommand;
import top.s1metro.s1mtr.client.render.DebugDepthOverlay;
import top.s1metro.s1mtr.client.render.DebugLineRenderer;
import top.s1metro.s1mtr.service.S1mtrConfig;

/**
 * 客户端入口。负责建立本模组自己的数据包发送通道，
 * 供客户端界面（如 {@code RailAdvancedSettingsScreen}）向服务端发送放样请求。
 */
public class S1mtraddonClient implements ClientModInitializer {

	public static final RegistryClient REGISTRY_CLIENT = new RegistryClient(S1mtraddon.REGISTRY);

	/** 与服务端 PlacementQueue.PROGRESS_CHANNEL 同字符串的进度推送通道。 */
	private static final net.minecraft.util.Identifier PROGRESS_CHANNEL = new net.minecraft.util.Identifier(S1mtraddon.MOD_ID, "placement_progress");

	@Override
	public void onInitializeClient() {
		REGISTRY_CLIENT.setupPackets(new Identifier(S1mtraddon.MOD_ID, "packet"));

		// MTR Logo 贴片的 logo 贴图带透明通道，走 cutout 渲染层
		net.fabricmc.fabric.api.blockrenderlayer.v1.BlockRenderLayerMap.INSTANCE.putBlock(
				top.s1metro.s1mtr.S1mtraddon.MTR_LOGO_BLOCK,
				net.minecraft.client.render.RenderLayer.getCutout());

		// 万向节点的旋转标记渲染（装了方速时方块不注册，此处也跳过）
		if (!top.s1metro.s1mtr.mixin.S1mtrMixinPlugin.isFangsuLoaded()) {
			net.fabricmc.fabric.api.client.rendering.v1.BlockEntityRendererRegistry.register(
					S1mtraddon.MULTI_DIRECTION_NODE_BLOCK_ENTITY,
					top.s1metro.s1mtr.client.render.MultiDirectionNodeRenderer::new);
		}

		// 自动速度连接器的预览线 + 快捷栏上方预期速度提示
		HudSpeedPreview.register();

		// 复合构建器的 3D 世界内方块预览
		CompositePreviewRenderer.register();

		// 接收服务端放样进度,在 ActionBar 显示(底部进度文字)
		ClientPlayNetworking.registerGlobalReceiver(PROGRESS_CHANNEL, (client, handler, buf, sender) -> {
			final boolean completed = buf.readBoolean();
			final int done = buf.readInt();
			final int total = buf.readInt();
			final String label = buf.readString();
			client.execute(() -> {
				final ClientPlayerEntity player = MinecraftClient.getInstance().player;
				if (player == null) {
					return;
				}
				if (completed) {
					player.sendMessage(Text.literal("§a" + label + " 完成"), true);
					return;
				}
				final int pct = total == 0 ? 0 : (int) Math.round(100.0 * done / total);
				player.sendMessage(Text.literal(String.format("§e[S1MTR] %s %d%%  (%d/%d)", label, pct, done, total)), true);
			});
		});

		// /getcarpos：获取最近一辆列车的计算原点与朝向
		GetCarPosCommand.register();

		// /s1ray：调试射线可视化（仅 debugMode=true 时注册，平时不出现该命令）
		if (S1mtrConfig.debugMode()) {
			S1RayCommand.register();
		}

		// 调试射线渲染（WorldRender 事件，仅当冻结线段非空时绘制）
		WorldRenderEvents.AFTER_TRANSLUCENT.register(DebugLineRenderer::render);

		// 调试：灰度渲染原始深度缓冲（HUD 叠加层，仅 debugDepthRaw 开启时绘制）
		DebugDepthOverlay.register();
	}
}
