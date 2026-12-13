package top.s1metro.s1mtr.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkSectionPos;
import org.mtr.mod.InitClient;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 车站颜色精确刷新：标记被烘焙成默认灰色的 section，车站数据补齐后只重刷这些位置。
 * <p>
 * MTR 通过 {@code InitClient.getStationColor} 在区块网格构建时把站台颜色烘焙进
 * 顶点色，查不到车站数据时返回默认灰色 {@value GRAY_COLOR}。烘焙后的顶点色无法
 * 运行时修改，唯一正确的更新方式是重建对应 section 的网格。
 * <p>
 * 刷新策略（不依赖任何位置/传送判定，对弱网、低 TPS 回弹、旁观者加速完全免疫）：
 * <ul>
 *   <li><b>标记</b>：网格构建线程调用 {@code getStationColor} 返回灰色时，把该方块
 *       位置记入 {@link #PENDING}（按区块位置去重，有数量上限）。</li>
 *   <li><b>确认</b>：MTR 数据响应写入客户端数据后，用 {@code findStation} 复查每个
 *       标记——现在能查到车站的才是"数据缺失期间被烘灰"的位置，仍然查不到的是
 *       本来就没有车站的普通灰色，直接丢弃。</li>
 *   <li><b>重刷</b>：确认位置所在 section 各调度一次
 *       {@link WorldRenderer#scheduleBlockRender(int, int, int)}，后台线程重建网格
 *       并烘焙出正确颜色。每个 section 只刷一次，数据新鲜时零重建。</li>
 * </ul>
 * 标记来自 ChunkBuilder 工作线程，因此使用并发容器；确认与重刷调度在主线程执行。
 */
public final class StationColorRefresh {

	/** MTR 查不到车站数据时返回的默认灰色（{@code 0x7F7F7F}）。 */
	public static final int GRAY_COLOR = 8355711;

	/** 灰色标记的方块数量上限，防止极端场景内存膨胀；超出后新标记丢弃。 */
	private static final int MAX_PENDING = 65536;

	/** key = 原版 {@link BlockPos#asLong()}，value = 标记时所在世界（用于丢弃跨维度旧标记）。 */
	private static final Map<Long, ClientWorld> PENDING = new ConcurrentHashMap<>();

	private StationColorRefresh() {
	}

	/** 网格构建线程调用：某车站颜色方块被烘焙成默认灰色时标记其位置。 */
	public static void markGray(BlockPos pos, ClientWorld world) {
		if (pos != null && world != null && PENDING.size() < MAX_PENDING) {
			PENDING.putIfAbsent(pos.asLong(), world);
		}
	}

	/** MTR 数据响应写入客户端数据后调用（见 {@code StationColorReloadMixin}）。 */
	public static void onDataResponse() {
		if (PENDING.isEmpty()) {
			return;
		}
		final MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null || client.worldRenderer == null) {
			return;
		}
		client.execute(() -> s1mtr$process(client));
	}

	private static void s1mtr$process(MinecraftClient client) {
		if (client.world == null || client.worldRenderer == null) {
			return;
		}
		final ClientWorld currentWorld = client.world;
		// 快照并整体清空：处理期间新产生的灰色标记留给下一次数据响应
		final Map<Long, ClientWorld> snapshot = new HashMap<>(PENDING);
		PENDING.clear();

		// 确认：仅当该位置现在能查到车站（覆盖数据已到达）才需要重刷；
		// 仍查不到的是本身就没有车站的普通灰色，丢弃即可。
		final Map<Long, BlockPos> sections = new HashMap<>();
		for (Map.Entry<Long, ClientWorld> entry : snapshot.entrySet()) {
			if (entry.getValue() != currentWorld) {
				continue;
			}
			final BlockPos pos = BlockPos.fromLong(entry.getKey());
			if (InitClient.findStation(new org.mtr.mapping.holder.BlockPos(pos)) != null) {
				// 同一 section 只需一次调度，取任一代表方块即可
				sections.putIfAbsent(
						ChunkSectionPos.asLong(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4), pos);
			}
		}

		if (sections.isEmpty()) {
			return;
		}
		final WorldRenderer renderer = client.worldRenderer;
		for (BlockPos representative : sections.values()) {
			renderer.scheduleBlockRender(representative.getX(), representative.getY(), representative.getZ());
		}
	}
}
