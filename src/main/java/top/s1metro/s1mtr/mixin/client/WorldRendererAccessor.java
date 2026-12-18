package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.render.Frustum;
import net.minecraft.client.render.WorldRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 暴露 {@link WorldRenderer} 当前帧的视锥体，供剔除服务使用真实视锥判定。
 * <p>
 * 该字段在 {@code setupFrustum} 中以相机位置 {@code setPosition}，因此
 * {@link Frustum#isVisible(net.minecraft.util.math.Box)} 直接接收世界坐标 AABB，
 * 与游戏自身区块/实体剔除口径完全一致，避免圆锥近似的边缘误判。
 */
@Mixin(WorldRenderer.class)
public interface WorldRendererAccessor {

	@Accessor("frustum")
	Frustum s1mtr$getFrustum();
}
