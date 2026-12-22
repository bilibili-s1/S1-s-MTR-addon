package top.s1metro.s1mtr.mixin.client;

import org.mtr.mod.render.StoredMatrixTransformations;
import org.mtr.mod.resource.StoredModelResourceBase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.client.render.DecorationGeometryCache;

/**
 * 预制体模型真实渲染捕获。
 * <p>
 * MTR 装饰物件（{@code RenderEyeCandy}）与各附属模组自带的预制体装饰（如 MSD 的
 * {@code RenderCatenaryModel}）最终都调用本接口的 {@code render(StoredMatrixTransformations, int)}：
 * 此时 {@code StoredMatrixTransformations} 已包含"方块锚点 + 朝向 + 手动偏移"的全部变换。
 * 从这里记下"该方块真正画出来的模型世界范围"，下一帧起用真实模型几何判定/画框，
 * 模型伸出方块时就不会因为方块本体被挡而整件剔除。
 * <p>
 * 接口默认方法注入失败时（不同 MTR 版本差异）静默跳过（{@code require = 0}）：
 * 该方块退化为"没有真实几何 → fail-open 不剔除"，不会误剔。
 */
@Mixin(StoredModelResourceBase.class)
public interface StoredModelResourceBaseRenderMixin {

	@Inject(
			method = "render(Lorg/mtr/mod/render/StoredMatrixTransformations;I)V",
			at = @At("HEAD"),
			require = 0
	)
	private void s1mtr$recordRenderedModel(StoredMatrixTransformations transformations, int light, CallbackInfo ci) {
		DecorationGeometryCache.s1mtr$recordRenderedModel((StoredModelResourceBase) this, transformations);
	}
}
