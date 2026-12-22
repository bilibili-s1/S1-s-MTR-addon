package top.s1metro.s1mtr.client.screen;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import org.mtr.mapping.holder.ClickableWidget;
import org.mtr.mapping.holder.MutableText;
import org.mtr.mapping.holder.Text;
import org.mtr.mapping.mapper.ButtonWidgetExtension;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mapping.mapper.GuiDrawing;
import org.mtr.mapping.mapper.SliderWidgetExtension;
import org.mtr.mapping.mapper.TextFieldWidgetExtension;
import org.mtr.mapping.mapper.TextHelper;
import org.mtr.mapping.tool.TextCase;
import org.mtr.mod.screen.MTRScreenBase;
import top.s1metro.s1mtr.service.S1mtrConfig;

import java.util.ArrayList;
import java.util.List;

public class S1mtrConfigScreen extends MTRScreenBase {

	/** 精细度滑块 1-4 对应的剔除分辨率百分比（开启高性能剔除时显示）。 */
	private static final int[] CULLING_RESOLUTION_PCT = {50, 58, 67, 100};

	private enum Tab {
		GENERAL("常规"), DEBUG("调试");

		final String label;

		Tab(String label) {
			this.label = label;
		}
	}

	private final MinecraftClient clientRef = MinecraftClient.getInstance();
	private final Screen parent;

	// 常规页
	private TextFieldWidgetExtension maxSpeedField;
	private TextFieldWidgetExtension perTickField;
	private ButtonWidgetExtension trainCullingButton;
	private CullingPrecisionSlider trainCullingPrecisionSlider;
	private ButtonWidgetExtension trainCullingHighPerfButton;

	// 调试页
	private ButtonWidgetExtension debugDepthRawButton;
	private ButtonWidgetExtension debugObstructedWireframeButton;
	private ButtonWidgetExtension debugInvertRenderButton;
	private ButtonWidgetExtension debugSilhouetteModeButton;
	private ButtonWidgetExtension debugAutoMergeLabelsButton;
	private DebugPrecisionSlider debugPrecisionSlider;

	// 标签页按钮
	private ButtonWidgetExtension tabGeneralButton;
	private ButtonWidgetExtension tabDebugButton;
	private Tab selectedTab = Tab.GENERAL;

	private ButtonWidgetExtension saveButton;

	// 每个控件对应的标签点击区域（用于 tooltip），按页分组
	private final List<Label> generalLabels = new ArrayList<>();
	private final List<Label> debugLabels = new ArrayList<>();

	private MutableText hoveredTooltip = null;

	private static final class Label {
		final int x, y, w, h;
		final String tooltipKey;

		Label(int x, int y, int w, int h, String tooltipKey) {
			this.x = x; this.y = y; this.w = w; this.h = h; this.tooltipKey = tooltipKey;
		}
	}

	public S1mtrConfigScreen(Screen parent) {
		super();
		this.parent = parent;
	}

	@Override
	protected void init2() {
		super.init2();

		final int panelW = 320;
		final int panelH = 350;
		final int panelX = (width - panelW) / 2;
		final int panelY = (height - panelH) / 2;

		// 标签页按钮
		tabGeneralButton = new ButtonWidgetExtension(
				panelX + 24, panelY + 32, 130, 18,
				tabLabel(Tab.GENERAL).getString(), button -> selectTab(Tab.GENERAL));
		addChild(new ClickableWidget(tabGeneralButton));
		// 调试页仅调试启动时可用：普通启动下标签按钮置灰不可点
		final boolean debugAllowed = S1mtrConfig.debugMode();
		tabDebugButton = new ButtonWidgetExtension(
				panelX + 166, panelY + 32, 130, 18,
				tabLabel(Tab.DEBUG).getString(), button -> selectTab(Tab.DEBUG));
		tabDebugButton.setActiveMapped(debugAllowed);
		if (!debugAllowed) {
			tabDebugButton.setMessage2(new Text(TextHelper.literal("§8调试（仅调试启动）").data));
		}
		addChild(new ClickableWidget(tabDebugButton));

		// ---------- 常规页控件 ----------
		maxSpeedField = new TextFieldWidgetExtension(
				panelX + 180, panelY + 70, 100, 18, 4, TextCase.DEFAULT, "[^\\d]", "");
		maxSpeedField.setText2(String.valueOf(S1mtrConfig.autoConnectorMaxSpeed()));
		addChild(new ClickableWidget(maxSpeedField));

		perTickField = new TextFieldWidgetExtension(
				panelX + 180, panelY + 100, 100, 18, 4, TextCase.DEFAULT, "[^\\d]", "");
		perTickField.setText2(String.valueOf(S1mtrConfig.placementPerTick()));
		addChild(new ClickableWidget(perTickField));

		trainCullingButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 130, 100, 18,
				toggleLabel("gui.s1mtr.config.train_culling", S1mtrConfig.trainCullingEnabled()).getString(),
				button -> toggleTrainCulling());
		addChild(new ClickableWidget(trainCullingButton));

		trainCullingPrecisionSlider = new CullingPrecisionSlider(
				panelX + 180, panelY + 160, 100, 18, S1mtrConfig.trainCullingPrecision());
		addChild(new ClickableWidget(trainCullingPrecisionSlider));

		trainCullingHighPerfButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 190, 100, 18,
				toggleLabel("gui.s1mtr.config.train_culling_high_perf", S1mtrConfig.trainCullingHighPerf()).getString(),
				button -> toggleTrainCullingHighPerf());
		addChild(new ClickableWidget(trainCullingHighPerfButton));

		generalLabels.add(new Label(panelX + 24, panelY + 70, 150, 18, "gui.s1mtr.config.auto_max_speed.tooltip"));
		generalLabels.add(new Label(panelX + 24, panelY + 100, 150, 18, "gui.s1mtr.config.placement_per_tick.tooltip"));
		generalLabels.add(new Label(panelX + 24, panelY + 130, 150, 18, "gui.s1mtr.config.train_culling.tooltip"));
		generalLabels.add(new Label(panelX + 24, panelY + 160, 150, 18, "gui.s1mtr.config.train_culling_precision.tooltip"));
		generalLabels.add(new Label(panelX + 24, panelY + 190, 150, 18, "gui.s1mtr.config.train_culling_high_perf.tooltip"));

		// ---------- 调试页控件 ----------
		debugDepthRawButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 100, 100, 18,
				toggleLabel("gui.s1mtr.config.debug_depth_raw", S1mtrConfig.debugDepthRaw()).getString(),
				button -> toggleDebugDepthRaw());
		addChild(new ClickableWidget(debugDepthRawButton));

		debugObstructedWireframeButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 130, 100, 18,
				toggleLabel("gui.s1mtr.config.debug_obstructed_wireframe", S1mtrConfig.debugObstructedWireframe()).getString(),
				button -> toggleDebugObstructedWireframe());
		addChild(new ClickableWidget(debugObstructedWireframeButton));

		debugLabels.add(new Label(panelX + 24, panelY + 100, 150, 18, "gui.s1mtr.config.debug_depth_raw.tooltip"));
		debugLabels.add(new Label(panelX + 24, panelY + 130, 150, 18, "gui.s1mtr.config.debug_obstructed_wireframe.tooltip"));

		debugInvertRenderButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 160, 100, 18,
				toggleLabel("gui.s1mtr.config.debug_invert_render", S1mtrConfig.debugInvertRender()).getString(),
				button -> toggleDebugInvertRender());
		addChild(new ClickableWidget(debugInvertRenderButton));

		debugSilhouetteModeButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 190, 100, 18,
				toggleLabel("gui.s1mtr.config.debug_silhouette_mode", S1mtrConfig.debugSilhouetteMode()).getString(),
				button -> toggleDebugSilhouetteMode());
		addChild(new ClickableWidget(debugSilhouetteModeButton));

		debugLabels.add(new Label(panelX + 24, panelY + 160, 150, 18, "gui.s1mtr.config.debug_invert_render.tooltip"));
		debugLabels.add(new Label(panelX + 24, panelY + 190, 150, 18, "gui.s1mtr.config.debug_silhouette_mode.tooltip"));

		debugPrecisionSlider = new DebugPrecisionSlider(
				panelX + 180, panelY + 220, 100, 18, S1mtrConfig.debugPrecision());
		addChild(new ClickableWidget(debugPrecisionSlider));
		debugLabels.add(new Label(panelX + 24, panelY + 220, 150, 18, "gui.s1mtr.config.debug_precision.tooltip"));

		debugAutoMergeLabelsButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 250, 100, 18,
				toggleLabel("gui.s1mtr.config.debug_auto_merge_labels", S1mtrConfig.get().debugAutoMergeLabels).getString(),
				button -> toggleDebugAutoMergeLabels());
		addChild(new ClickableWidget(debugAutoMergeLabelsButton));
		debugLabels.add(new Label(panelX + 24, panelY + 250, 150, 18, "gui.s1mtr.config.debug_auto_merge_labels.tooltip"));

		saveButton = new ButtonWidgetExtension(panelX + panelW / 2 - 70, panelY + panelH - 44, 140, 20,
				TextHelper.translatable("gui.s1mtr.config.save"), button -> saveConfig());
		addChild(new ClickableWidget(saveButton));

		// 默认显示常规页
		applyTabVisibility();
	}

	/** 切换标签页：显示对应控件，隐藏另一页。 */
	private void selectTab(Tab tab) {
		selectedTab = tab;
		applyTabVisibility();
		tabGeneralButton.setMessage2(tabLabel(Tab.GENERAL));
		tabDebugButton.setMessage2(tabLabel(Tab.DEBUG));
	}

	private void applyTabVisibility() {
		boolean general = selectedTab == Tab.GENERAL;
		maxSpeedField.setVisibleMapped(general);
		perTickField.setVisibleMapped(general);
		trainCullingButton.setVisibleMapped(general);
		trainCullingPrecisionSlider.setVisibleMapped(general);
		trainCullingHighPerfButton.setVisibleMapped(general);

		final boolean debugVisible = !general && S1mtrConfig.debugMode();
		debugDepthRawButton.setVisibleMapped(debugVisible);
		debugObstructedWireframeButton.setVisibleMapped(debugVisible);
		debugInvertRenderButton.setVisibleMapped(debugVisible);
		debugSilhouetteModeButton.setVisibleMapped(debugVisible);
		debugAutoMergeLabelsButton.setVisibleMapped(debugVisible);
		debugPrecisionSlider.setVisibleMapped(debugVisible);
	}

	/** 标签按钮文字：选中的高亮。 */
	private Text tabLabel(Tab tab) {
		String prefix = selectedTab == tab ? "§e" : "§7";
		return new Text(TextHelper.literal(prefix + tab.label).data);
	}

	/** 开关按钮文字：开=绿，关=灰。 */
	private static Text toggleLabel(String key, boolean on) {
		String name = TextHelper.translatable(key).getString();
		return new Text(TextHelper.literal(name + ": " + (on ? "§a开" : "§7关")).data);
	}

	private void toggleTrainCulling() {
		S1mtrConfig.get().trainCullingEnabled = !S1mtrConfig.get().trainCullingEnabled;
		S1mtrConfig.save();
		trainCullingButton.setMessage2(toggleLabel("gui.s1mtr.config.train_culling", S1mtrConfig.trainCullingEnabled()));
	}

	private void toggleTrainCullingHighPerf() {
		S1mtrConfig.get().trainCullingHighPerf = !S1mtrConfig.get().trainCullingHighPerf;
		S1mtrConfig.save();
		trainCullingHighPerfButton.setMessage2(toggleLabel("gui.s1mtr.config.train_culling_high_perf", S1mtrConfig.trainCullingHighPerf()));
		// 开关切换后滑块含义变化（检查点档位 <-> 剔除分辨率），刷新显示
		trainCullingPrecisionSlider.s1mtr$refreshMessage();
	}

	private void toggleDebugDepthRaw() {
		S1mtrConfig.get().debugDepthRaw = !S1mtrConfig.get().debugDepthRaw;
		S1mtrConfig.save();
		debugDepthRawButton.setMessage2(toggleLabel("gui.s1mtr.config.debug_depth_raw", S1mtrConfig.debugDepthRaw()));
	}

	private void toggleDebugObstructedWireframe() {
		S1mtrConfig.get().debugObstructedWireframe = !S1mtrConfig.get().debugObstructedWireframe;
		S1mtrConfig.save();
		debugObstructedWireframeButton.setMessage2(toggleLabel("gui.s1mtr.config.debug_obstructed_wireframe", S1mtrConfig.debugObstructedWireframe()));
	}

	private void toggleDebugInvertRender() {
		S1mtrConfig.get().debugInvertRender = !S1mtrConfig.get().debugInvertRender;
		S1mtrConfig.save();
		debugInvertRenderButton.setMessage2(toggleLabel("gui.s1mtr.config.debug_invert_render", S1mtrConfig.debugInvertRender()));
	}

	private void toggleDebugSilhouetteMode() {
		S1mtrConfig.get().debugSilhouetteMode = !S1mtrConfig.get().debugSilhouetteMode;
		S1mtrConfig.save();
		debugSilhouetteModeButton.setMessage2(toggleLabel("gui.s1mtr.config.debug_silhouette_mode", S1mtrConfig.debugSilhouetteMode()));
	}

	private void toggleDebugAutoMergeLabels() {
		S1mtrConfig.get().debugAutoMergeLabels = !S1mtrConfig.get().debugAutoMergeLabels;
		S1mtrConfig.save();
		debugAutoMergeLabelsButton.setMessage2(toggleLabel("gui.s1mtr.config.debug_auto_merge_labels", S1mtrConfig.get().debugAutoMergeLabels));
	}

	/**
	 * 剔除精细度纯滑块。
	 * <p>
	 * 未开高性能剔除：滑块 = 检查点档位（1-4），显示数字。
	 * 开启高性能剔除：滑块 = 剔除分辨率档位，显示对应百分比（50%/58%/67%/100%，数字越大分辨率越高）。
	 */
	private static final class CullingPrecisionSlider extends SliderWidgetExtension {

		private CullingPrecisionSlider(int x, int y, int width, int height, int precision) {
			super(x, y, width, height, TextHelper.literal(s1mtr$format(precision)));
			value = Math.max(0.0D, Math.min(1.0D, (precision - 1) / 3.0D));
		}

		@Override
		protected void updateMessage2() {
			setMessage2(new Text(TextHelper.literal(s1mtr$format(s1mtr$precision())).data));
		}

		@Override
		protected void applyValue2() {
			S1mtrConfig.get().trainCullingPrecision = s1mtr$precision();
			S1mtrConfig.save();
		}

		/** 开关切换后由外部调用，刷新滑块文本。 */
		private void s1mtr$refreshMessage() {
			updateMessage2();
		}

		private int s1mtr$precision() {
			return Math.max(1, Math.min(4, (int) Math.round(value * 3.0D) + 1));
		}

		private static String s1mtr$format(int precision) {
			if (S1mtrConfig.trainCullingHighPerf()) {
				return CULLING_RESOLUTION_PCT[Math.max(1, Math.min(4, precision)) - 1] + "%";
			}
			return String.valueOf(precision);
		}
	}

	/** 调试精度纯滑块：0=世界空间线框+全时剔除（灰度深度走方块着色器），1=轨道隐藏，2=轨道点+超视角剔除指示，3=完整线框，4=弯针。 */
	private static final class DebugPrecisionSlider extends SliderWidgetExtension {

		private DebugPrecisionSlider(int x, int y, int width, int height, int precision) {
			super(x, y, width, height, TextHelper.literal(s1mtr$format(precision)));
			value = Math.max(0.0D, Math.min(1.0D, precision / 4.0D));
		}

		@Override
		protected void updateMessage2() {
			setMessage2(new Text(TextHelper.literal(s1mtr$format(s1mtr$precision())).data));
		}

		@Override
		protected void applyValue2() {
			S1mtrConfig.get().debugPrecision = s1mtr$precision();
			S1mtrConfig.save();
			updateMessage2();
		}

		private int s1mtr$precision() {
			return Math.max(0, Math.min(4, (int) Math.round(value * 4.0D)));
		}

		private static String s1mtr$format(int precision) {
			return Math.max(0, Math.min(4, precision)) + " 档";
		}
	}

	private void saveConfig() {
		final int maxSpeed = clamp(parseInt(maxSpeedField.getText2()), 1, 1000, S1mtrConfig.autoConnectorMaxSpeed());
		final int perTick = clamp(parseInt(perTickField.getText2()), 1, 1024, S1mtrConfig.placementPerTick());
		S1mtrConfig.get().autoConnectorMaxSpeed = maxSpeed;
		S1mtrConfig.get().placementPerTick = perTick;
		S1mtrConfig.save();
		clientRef.setScreen(parent);
	}

	private static int parseInt(String s) {
		try {
			return Integer.parseInt(s.trim());
		} catch (Exception e) {
			return -1;
		}
	}

	private static int clamp(int v, int min, int max, int fallback) {
		if (v < min || v > max) {
			return fallback;
		}
		return v;
	}

	@Override
	public void render(GraphicsHolder graphicsHolder, int mouseX, int mouseY, float delta) {
		renderBackground(graphicsHolder);

		final int panelW = 320;
		final int panelH = 350;
		final int panelX = (width - panelW) / 2;
		final int panelY = (height - panelH) / 2;
		final int panelX2 = panelX + panelW;
		final int panelY2 = panelY + panelH;

		final GuiDrawing guiDrawing = new GuiDrawing(graphicsHolder);
		guiDrawing.beginDrawingRectangle();
		guiDrawing.drawRectangle(panelX, panelY, panelX2, panelY2, 0xFE202028);
		guiDrawing.drawRectangle(panelX, panelY, panelX2, panelY + 1, 0xFFFFFFFF);
		guiDrawing.drawRectangle(panelX, panelY2 - 1, panelX2, panelY2, 0xFF404050);
		guiDrawing.drawRectangle(panelX, panelY, panelX + 1, panelY2, 0xFF808090);
		guiDrawing.drawRectangle(panelX2 - 1, panelY, panelX2, panelY2, 0xFF808090);
		guiDrawing.finishDrawingRectangle();

		final MutableText title = TextHelper.translatable("gui.s1mtr.config.title");
		graphicsHolder.drawCenteredText(title, width / 2, panelY + 16, 0xFFFFFF);

		// 当前页标签
		final List<Label> labels = selectedTab == Tab.GENERAL ? generalLabels : debugLabels;
		for (Label label : labels) {
			String name = TextHelper.translatable(label.tooltipKey.replace(".tooltip", "")).getString();
			graphicsHolder.drawText(TextHelper.literal(name),
					label.x, label.y + 5, -1, false, GraphicsHolder.getDefaultLight());
		}

		hoveredTooltip = null;
		for (Label label : labels) {
			if (inRect(mouseX, mouseY, label.x, label.y, label.w, label.h)) {
				hoveredTooltip = TextHelper.translatable(label.tooltipKey);
				break;
			}
		}

		super.render(graphicsHolder, mouseX, mouseY, delta);

		if (hoveredTooltip != null) {
			drawTooltip(graphicsHolder, hoveredTooltip, mouseX, mouseY);
		}
	}

	private void drawTooltip(GraphicsHolder graphicsHolder, MutableText text, int mouseX, int mouseY) {
		final String[] lines = text.getString().split("\\n");
		final int padding = 4;
		final int lineHeight = 12;
		final int maxWidth = 240;
		int widest = 0;
		for (String line : lines) {
			widest = Math.max(widest, line.length() * 7);
		}
		final int textWidth = Math.min(maxWidth, widest + padding * 2);
		final int boxH = lineHeight * lines.length + padding * 2;
		final int boxX = Math.min(mouseX + 12, width - textWidth - 4);
		final int boxY = Math.min(mouseY + 12, height - boxH - 4);

		final GuiDrawing guiDrawing = new GuiDrawing(graphicsHolder);
		guiDrawing.beginDrawingRectangle();
		guiDrawing.drawRectangle(boxX, boxY, boxX + textWidth, boxY + boxH, 0xF0202028);
		guiDrawing.drawRectangle(boxX, boxY, boxX + textWidth, boxY + 1, 0xFF808090);
		guiDrawing.drawRectangle(boxX, boxY + boxH - 1, boxX + textWidth, boxY + boxH, 0xFF808090);
		guiDrawing.finishDrawingRectangle();

		for (int i = 0; i < lines.length; i++) {
			graphicsHolder.drawText(TextHelper.literal(lines[i]), boxX + padding, boxY + padding + i * lineHeight,
					0xFFFFFF, false, GraphicsHolder.getDefaultLight());
		}
	}

	private static boolean inRect(int mx, int my, int x, int y, int w, int h) {
		return mx >= x && mx <= x + w && my >= y && my <= y + h;
	}
}
