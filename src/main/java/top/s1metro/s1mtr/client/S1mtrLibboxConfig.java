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

		// 调试选项单独一个标签页：仅调试启动（DebugMode.active()，与 Libbox 同一判据）时可改；
		// 普通启动下页面只留一行提示，所有调试开关不暴露、不生效（config.json 里旧值也被忽略）。
		if (!S1mtrConfig.debugMode()) {
			spec.page(UiText.translate("gui.s1mtr.config.debug_mode"))
					.text(UiText.translate("gui.s1mtr.config.debug_requires_debug"));
			return spec;
		}
		final ConfigSpec.Page debugPage = spec.page(UiText.translate("gui.s1mtr.config.debug_mode"));

		debugPage.toggle("debugDepthRaw",
				UiText.translate("gui.s1mtr.config.debug_depth_raw"),
				UiText.translate("gui.s1mtr.config.debug_depth_raw.tooltip"),
				S1mtrConfig.debugDepthRaw(), false,
				value -> S1mtrConfig.get().debugDepthRaw = value);

		debugPage.toggle("debugObstructedWireframe",
				UiText.translate("gui.s1mtr.config.debug_obstructed_wireframe"),
				UiText.translate("gui.s1mtr.config.debug_obstructed_wireframe.tooltip"),
				S1mtrConfig.debugObstructedWireframe(), false,
				value -> S1mtrConfig.get().debugObstructedWireframe = value);

		debugPage.toggle("debugInvertRender",
				UiText.translate("gui.s1mtr.config.debug_invert_render"),
				UiText.translate("gui.s1mtr.config.debug_invert_render.tooltip"),
				S1mtrConfig.debugInvertRender(), false,
				value -> S1mtrConfig.get().debugInvertRender = value);

		debugPage.toggle("debugSilhouetteMode",
				UiText.translate("gui.s1mtr.config.debug_silhouette_mode"),
				UiText.translate("gui.s1mtr.config.debug_silhouette_mode.tooltip"),
				S1mtrConfig.debugSilhouetteMode(), false,
				value -> S1mtrConfig.get().debugSilhouetteMode = value);

		debugPage.sliderOnly("debugPrecision",
				UiText.translate("gui.s1mtr.config.debug_precision"),
				UiText.translate("gui.s1mtr.config.debug_precision.tooltip"),
				S1mtrConfig.debugPrecision(), 0, 4, 1,
				value -> S1mtrConfig.get().debugPrecision = value);

		return spec;
	}
}
