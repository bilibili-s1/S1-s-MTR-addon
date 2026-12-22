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

		// /s1ray：调试射线可视化（仅调试启动时注册，平时不出现该命令）
		if (S1mtrConfig.debugMode()) {
			S1RayCommand.register();
		}

		// 调试射线渲染（WorldRender 事件，仅当冻结线段非空时绘制）
		WorldRenderEvents.AFTER_TRANSLUCENT.register(DebugLineRenderer::render);

		// 调试：灰度渲染原始深度缓冲（HUD 叠加层，仅 debugDepthRaw 开启时绘制）
		DebugDepthOverlay.register();

		// 拦截 EntityCulling 对 MTR 物件的剔除：MTR 自定义渲染的几何常超出方块/实体包围盒，
		// 这些剔除模组没有对 MTR 特调，方块一出屏幕/被遮挡就跳过整个方块实体，导致物件凭空消失。
		// MTR 物件统一由本模组的深度剔除判定可见性，这里把 org.mtr.* 加入其动态白名单。
		s1mtr$ensureEntityCullingWhitelist();
		net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK.register(
				client -> s1mtr$ensureEntityCullingWhitelist());
	}

	/** EntityCulling 是否已处理（已注册白名单或确认未安装）。 */
	private static boolean s1mtr$entityCullingHandled;

	private static void s1mtr$ensureEntityCullingWhitelist() {
		if (s1mtr$entityCullingHandled) {
			return;
		}
		try {
			final Class<?> base = Class.forName("dev.tr7zw.entityculling.EntityCullingModBase");
			final Object instance = base.getField("instance").get(null);
			if (instance == null) {
				return;
			}
			final java.lang.reflect.Method addBlockEntity = base.getMethod(
					"addDynamicBlockEntityWhitelist", java.util.function.Function.class);
			addBlockEntity.invoke(instance, (java.util.function.Function<Object, Boolean>) blockEntity ->
					blockEntity != null && blockEntity.getClass().getName().startsWith("org.mtr."));
			final java.lang.reflect.Method addEntity = base.getMethod(
					"addDynamicEntityWhitelist", java.util.function.Function.class);
			addEntity.invoke(instance, (java.util.function.Function<Object, Boolean>) entity ->
					entity != null && entity.getClass().getName().startsWith("org.mtr."));
			s1mtr$entityCullingHandled = true;
		} catch (ClassNotFoundException e) {
			// 未安装 EntityCulling
			s1mtr$entityCullingHandled = true;
		} catch (Throwable ignored) {
			// 版本不匹配等：下次 tick 再试
		}
	}
}
