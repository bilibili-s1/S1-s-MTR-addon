package top.s1metro.s1mtr.service;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.util.math.Vec3d;

/**
 * 调试视点覆盖（{@code /s1ray show <PlayerName>}）：把剔除判定与调试线框的
 * 观察视点从本地相机切到指定玩家，用于排查"某玩家视角下剔除是否正确"。
 * <p>
 * 目标玩家来自客户端已同步的实体（{@link net.minecraft.client.world.ClientWorld#getPlayers()}）——
 * 双方互在加载区块内时该实体存在，因此无需任何服务端通信或网络包。
 * 找不到/已离开加载区块时视为未激活，所有调用方回退到本地相机，行为与未开启 show 完全一致。
 * <p>
 * 一次只覆盖一个玩家；眼位/朝向实体每帧读取（玩家会移动），不缓存。
 */
public final class DebugViewpointService {

	private static final class Holder {
		private static final DebugViewpointService INSTANCE = new DebugViewpointService();
	}

	public static DebugViewpointService get() {
		return Holder.INSTANCE;
	}

	/** 目标玩家名（IgnoreCase 匹配），null = 未激活。 */
	private String targetName = null;

	private DebugViewpointService() {
	}

	/** 设置目标玩家；仅记录名字，实体解析在每次 {@link #s1mtr$eyePos()} 时进行。 */
	public void s1mtr$setTarget(String name) {
		this.targetName = (name == null || name.isEmpty()) ? null : name;
	}

	public void s1mtr$clear() {
		this.targetName = null;
	}

	public boolean s1mtr$isActive() {
		return targetName != null;
	}

	public String s1mtr$getTargetName() {
		return targetName;
	}

	/**
	 * 解析目标玩家当前眼睛位置。找不到（未加载/已离开）返回 null。
	 * MinecraftClient.world.getPlayers() 只含客户端已同步的玩家实体，无需网络包。
	 */
	public Vec3d s1mtr$eyePos(MinecraftClient client) {
		AbstractClientPlayerEntity player = s1mtr$resolve(client);
		return player == null ? null : player.getEyePos();
	}

	/** 目标玩家朝向 {yaw, pitch}；找不到返回 null。 */
	public float[] s1mtr$rotation(MinecraftClient client) {
		AbstractClientPlayerEntity player = s1mtr$resolve(client);
		return player == null ? null : new float[]{player.getYaw(), player.getPitch()};
	}

	/** 目标玩家是否在客户端世界中可见（双方互在加载区块内）。 */
	public boolean s1mtr$isTargetLoaded(MinecraftClient client) {
		return s1mtr$resolve(client) != null;
	}

	private AbstractClientPlayerEntity s1mtr$resolve(MinecraftClient client) {
		if (targetName == null || client == null || client.world == null) {
			return null;
		}
		for (AbstractClientPlayerEntity player : client.world.getPlayers()) {
			if (player.getName().getString().equalsIgnoreCase(targetName)) {
				return player;
			}
		}
		return null;
	}
}
