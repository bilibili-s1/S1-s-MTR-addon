package top.s1metro.s1mtr.mixin.client;

import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取 Rail 的受保护端点坐标，供轨道遮挡剔除采样。 */
@Mixin(Rail.class)
public interface RailAccessor {

	@Accessor("position1")
	Position s1mtr$getPosition1();

	@Accessor("position2")
	Position s1mtr$getPosition2();
}
