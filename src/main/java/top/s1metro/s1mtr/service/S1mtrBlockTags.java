package top.s1metro.s1mtr.service;

import net.minecraft.block.Block;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.util.Identifier;

/**
 * 本模组注册的方块标签。
 *
 * <p>{@link #NO_RAY_OCCLUSION} 收录 MTR 屏蔽门、玻璃护栏、站牌/站名、路线牌、
 * PIDS 显示屏、时钟等"特殊方块"。这类方块往往用不透明的模型方块承载文字或
 * 动态贴图，但实际应透光：射线不应被它们阻挡，渲染也不应因它们被剔除。
 */
public final class S1mtrBlockTags {

	/** 不阻挡剔除射线、且自身不参与遮挡剔除的方块。 */
	public static final TagKey<Block> NO_RAY_OCCLUSION = TagKey.of(
			RegistryKeys.BLOCK, new Identifier("s1mtraddon", "no_ray_occlusion"));

	private S1mtrBlockTags() {
	}
}
