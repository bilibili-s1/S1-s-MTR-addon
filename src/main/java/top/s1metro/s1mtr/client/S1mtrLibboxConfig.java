package top.s1metro.s1mtr.client;

import java.util.LinkedHashMap;

import smile_libbox.api.ui.ConfigSpec;
import smile_libbox.api.ui.UiText;
import top.s1metro.s1mtr.service.S1mtrConfig;

/**
 * S1MTR 配置页的 Libbox 数据描述。
 *
 * <p>只在这里引用 {@code smile_libbox.api.ui}；入口类通过反射调用本类，
 * 因此 dev 环境缺库时不会因常量池解析失败而崩，仍可回退旧配置页。</p>
 */
public final class S1mtrLibboxConfig {

	private S1mtrLibboxConfig() {
	}

	/** 供 Mod Menu 入口反射调用：直接拿到 Libbox 构建的界面句柄。 */
	public static Object createScreen(Object parent) {
		return smile_libbox.api.ui.Ui.config(parent, build(parent));
	}

	/** 供 Mod Menu 入口调用：构建一份纯数据的配置页。 */
	public static ConfigSpec build(Object parent) {
		final ConfigSpec spec = new ConfigSpec(
				UiText.translate("gui.s1mtr.config.title"), parent, S1mtrConfig::save);
		final ConfigSpec.Page page = spec.page(UiText.translate("gui.s1mtr.config.title"));

		page.number("autoConnectorMaxSpeed",
				UiText.translate("gui.s1mtr.config.auto_max_speed"),
				UiText.translate("gui.s1mtr.config.auto_max_speed.tooltip"),
				S1mtrConfig.autoConnectorMaxSpeed(), 1, 1000, 80,
				value -> S1mtrConfig.get().autoConnectorMaxSpeed = value);

		page.number("placementPerTick",
				UiText.translate("gui.s1mtr.config.placement_per_tick"),
				UiText.translate("gui.s1mtr.config.placement_per_tick.tooltip"),
				S1mtrConfig.placementPerTick(), 1, 1024, 256,
				value -> S1mtrConfig.get().placementPerTick = value);

		final LinkedHashMap<Integer, UiText> previewStyles = new LinkedHashMap<>();
		previewStyles.put(0, UiText.translate("gui.s1mtr.config.preview_style.default"));
		previewStyles.put(1, UiText.translate("gui.s1mtr.config.preview_style.flat"));
		page.cycle("compositePreviewStyle",
				UiText.translate("gui.s1mtr.config.composite_preview_style"),
				UiText.translate("gui.s1mtr.config.composite_preview_style.tooltip"),
				previewStyles, S1mtrConfig.compositePreviewStyle(), 0,
				value -> S1mtrConfig.get().compositePreviewStyle = value);

		page.toggle("trainCullingEnabled",
				UiText.translate("gui.s1mtr.config.train_culling"),
				UiText.translate("gui.s1mtr.config.train_culling.tooltip"),
				S1mtrConfig.trainCullingEnabled(), true,
				value -> S1mtrConfig.get().trainCullingEnabled = value);
		final ConfigSpec.Row cullingRow = page.last();

		page.toggle("trainCullingHighPerf",
				UiText.translate("gui.s1mtr.config.train_culling_high_perf"),
				UiText.translate("gui.s1mtr.config.train_culling_high_perf.tooltip"),
				S1mtrConfig.trainCullingHighPerf(), false,
				value -> S1mtrConfig.get().trainCullingHighPerf = value);
		page.last().requires(cullingRow);

		page.sliderOnly("trainCullingPrecision",
				UiText.translate("gui.s1mtr.config.train_culling_precision"),
				UiText.translate("gui.s1mtr.config.train_culling_precision.tooltip"),
				S1mtrConfig.trainCullingPrecision(), 1, 4, 1,
				value -> S1mtrConfig.get().trainCullingPrecision = value)
				.last()
				.requires(cullingRow);

		// 调试选项单独一个标签页：非调试启动时开关仍然可见，但整页被 enabledWhen 禁用
		// （控件置灰、点击无效，悬停提示怎么开启）—— 用的是 Libbox 1.0.30 的行级谓词。
		final ConfigSpec.Page debugPage = spec.page(UiText.translate("gui.s1mtr.config.debug_mode"));
		final java.util.function.Supplier<Boolean> debugGate = S1mtrConfig::debugMode;

		debugPage.toggle("debugDepthRaw",
				UiText.translate("gui.s1mtr.config.debug_depth_raw"),
				UiText.translate("gui.s1mtr.config.debug_depth_raw.tooltip"),
				S1mtrConfig.debugDepthRaw(), false,
				value -> S1mtrConfig.get().debugDepthRaw = value)
				.last().enabledWhen(debugGate)
				.disabledTip(UiText.translate("gui.s1mtr.config.debug_requires_debug"));

		debugPage.toggle("debugObstructedWireframe",
				UiText.translate("gui.s1mtr.config.debug_obstructed_wireframe"),
				UiText.translate("gui.s1mtr.config.debug_obstructed_wireframe.tooltip"),
				S1mtrConfig.debugObstructedWireframe(), false,
				value -> S1mtrConfig.get().debugObstructedWireframe = value)
				.last().enabledWhen(debugGate)
				.disabledTip(UiText.translate("gui.s1mtr.config.debug_requires_debug"));

		debugPage.toggle("debugInvertRender",
				UiText.translate("gui.s1mtr.config.debug_invert_render"),
				UiText.translate("gui.s1mtr.config.debug_invert_render.tooltip"),
				S1mtrConfig.debugInvertRender(), false,
				value -> S1mtrConfig.get().debugInvertRender = value)
				.last().enabledWhen(debugGate)
				.disabledTip(UiText.translate("gui.s1mtr.config.debug_requires_debug"));

		debugPage.toggle("debugSilhouetteMode",
				UiText.translate("gui.s1mtr.config.debug_silhouette_mode"),
				UiText.translate("gui.s1mtr.config.debug_silhouette_mode.tooltip"),
				S1mtrConfig.debugSilhouetteMode(), false,
				value -> S1mtrConfig.get().debugSilhouetteMode = value)
				.last().enabledWhen(debugGate)
				.disabledTip(UiText.translate("gui.s1mtr.config.debug_requires_debug"));

		debugPage.sliderOnly("debugPrecision",
				UiText.translate("gui.s1mtr.config.debug_precision"),
				UiText.translate("gui.s1mtr.config.debug_precision.tooltip"),
				S1mtrConfig.debugPrecision(), 0, 4, 1,
				value -> S1mtrConfig.get().debugPrecision = value)
				.last().enabledWhen(debugGate)
				.disabledTip(UiText.translate("gui.s1mtr.config.debug_requires_debug"));

		return spec;
	}
}
