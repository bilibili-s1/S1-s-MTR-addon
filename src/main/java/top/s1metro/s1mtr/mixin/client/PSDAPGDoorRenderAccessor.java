package top.s1metro.s1mtr.mixin.client;

import org.mtr.mod.render.RenderPSDAPGDoor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取 RenderPSDAPGDoor 的门类型（0/1 PSD、2 APG、3/4 电梯门），用于按真实门扇模型算可动部件盒。 */
@Mixin(RenderPSDAPGDoor.class)
public interface PSDAPGDoorRenderAccessor {

	@Accessor("type")
	int s1mtr$getDoorType();
}
