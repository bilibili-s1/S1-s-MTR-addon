package top.s1metro.s1mtr.mixin.client;

import org.mtr.mod.render.StoredMatrixTransformations;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(StoredMatrixTransformations.class)
public interface StoredMatrixTransformationsAccessor {

	@Accessor("initialTranslateX")
	double s1mtr$getInitialTranslateX();

	@Accessor("initialTranslateY")
	double s1mtr$getInitialTranslateY();

	@Accessor("initialTranslateZ")
	double s1mtr$getInitialTranslateZ();

	@Accessor("useDefaultOffset")
	boolean s1mtr$useDefaultOffset();
}
