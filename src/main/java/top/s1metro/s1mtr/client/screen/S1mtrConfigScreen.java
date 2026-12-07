package top.s1metro.s1mtr.client.screen;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import org.mtr.mapping.holder.ClickableWidget;
import org.mtr.mapping.holder.MutableText;
import org.mtr.mapping.holder.Text;
import org.mtr.mapping.mapper.ButtonWidgetExtension;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mapping.mapper.GuiDrawing;
import org.mtr.mapping.mapper.TextFieldWidgetExtension;
import org.mtr.mapping.mapper.TextHelper;
import org.mtr.mapping.tool.TextCase;
import org.mtr.mod.screen.MTRScreenBase;
import top.s1metro.s1mtr.service.S1mtrConfig;

public class S1mtrConfigScreen extends MTRScreenBase {

	private final MinecraftClient clientRef = MinecraftClient.getInstance();
	private final Screen parent;

	private TextFieldWidgetExtension maxSpeedField;
	private TextFieldWidgetExtension perTickField;
	private ButtonWidgetExtension saveButton;
	private ButtonWidgetExtension trainCullingButton;
	private ButtonWidgetExtension trainCullingPrecisionButton;

	private int maxSpeedLabelX, maxSpeedLabelY, maxSpeedLabelW, maxSpeedLabelH;
	private int perTickLabelX, perTickLabelY, perTickLabelW, perTickLabelH;
	private int trainCullingLabelX, trainCullingLabelY, trainCullingLabelW, trainCullingLabelH;
	private int trainCullingPrecisionLabelX, trainCullingPrecisionLabelY, trainCullingPrecisionLabelW, trainCullingPrecisionLabelH;
	private MutableText hoveredTooltip = null;

	public S1mtrConfigScreen(Screen parent) {
		super();
		this.parent = parent;
	}

	@Override
	protected void init2() {
		super.init2();

		final int panelW = 320;
		final int panelH = 290;
		final int panelX = (width - panelW) / 2;
		final int panelY = (height - panelH) / 2;

		maxSpeedField = new TextFieldWidgetExtension(
				panelX + 180, panelY + 50, 100, 18, 4, TextCase.DEFAULT, "[^\\d]", "");
		maxSpeedField.setText2(String.valueOf(S1mtrConfig.autoConnectorMaxSpeed()));
		addChild(new ClickableWidget(maxSpeedField));

		perTickField = new TextFieldWidgetExtension(
				panelX + 180, panelY + 90, 100, 18, 4, TextCase.DEFAULT, "[^\\d]", "");
		perTickField.setText2(String.valueOf(S1mtrConfig.placementPerTick()));
		addChild(new ClickableWidget(perTickField));

		trainCullingButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 130, 100, 18,
				TextHelper.literal(TextHelper.translatable("gui.s1mtr.config.train_culling").getString() + ": " + (S1mtrConfig.trainCullingEnabled() ? "开" : "关")),
				button -> toggleTrainCulling());
		addChild(new ClickableWidget(trainCullingButton));

		trainCullingPrecisionButton = new ButtonWidgetExtension(
				panelX + 180, panelY + 160, 100, 18,
				TextHelper.literal(TextHelper.translatable("gui.s1mtr.config.train_culling_precision").getString() + ": " + S1mtrConfig.trainCullingPrecision()),
				button -> toggleTrainCullingPrecision());
		addChild(new ClickableWidget(trainCullingPrecisionButton));

		saveButton = new ButtonWidgetExtension(panelX + panelW / 2 - 70, panelY + panelH - 44, 140, 20,
				TextHelper.translatable("gui.s1mtr.config.save"), button -> saveConfig());
		addChild(new ClickableWidget(saveButton));

		maxSpeedLabelX = panelX + 24;
		maxSpeedLabelY = panelY + 50;
		maxSpeedLabelW = 150;
		maxSpeedLabelH = 18;

		perTickLabelX = panelX + 24;
		perTickLabelY = panelY + 90;
		perTickLabelW = 150;
		perTickLabelH = 18;

		trainCullingLabelX = panelX + 24;
		trainCullingLabelY = panelY + 130;
		trainCullingLabelW = 150;
		trainCullingLabelH = 18;

		trainCullingPrecisionLabelX = panelX + 24;
		trainCullingPrecisionLabelY = panelY + 160;
		trainCullingPrecisionLabelW = 150;
		trainCullingPrecisionLabelH = 18;
	}

	private void toggleTrainCulling() {
		S1mtrConfig.get().trainCullingEnabled = !S1mtrConfig.get().trainCullingEnabled;
		S1mtrConfig.save();
		trainCullingButton.setMessage2(new Text(TextHelper.literal(TextHelper.translatable("gui.s1mtr.config.train_culling").getString() + ": " + (S1mtrConfig.trainCullingEnabled() ? "开" : "关")).data));
	}

	private void toggleTrainCullingPrecision() {
		int p = S1mtrConfig.trainCullingPrecision();
		p = p % 4 + 1;
		S1mtrConfig.get().trainCullingPrecision = p;
		S1mtrConfig.save();
		trainCullingPrecisionButton.setMessage2(new Text(TextHelper.literal(TextHelper.translatable("gui.s1mtr.config.train_culling_precision").getString() + ": " + S1mtrConfig.trainCullingPrecision()).data));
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
		final int panelH = 290;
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

		graphicsHolder.drawText(TextHelper.translatable("gui.s1mtr.config.auto_max_speed"),
				maxSpeedLabelX, maxSpeedLabelY + 5, -1, false, GraphicsHolder.getDefaultLight());
		graphicsHolder.drawText(TextHelper.translatable("gui.s1mtr.config.placement_per_tick"),
				perTickLabelX, perTickLabelY + 5, -1, false, GraphicsHolder.getDefaultLight());
		graphicsHolder.drawText(TextHelper.translatable("gui.s1mtr.config.train_culling"),
				trainCullingLabelX, trainCullingLabelY + 5, -1, false, GraphicsHolder.getDefaultLight());
		graphicsHolder.drawText(TextHelper.translatable("gui.s1mtr.config.train_culling_precision"),
				trainCullingPrecisionLabelX, trainCullingPrecisionLabelY + 5, -1, false, GraphicsHolder.getDefaultLight());

		hoveredTooltip = null;
		if (inRect(mouseX, mouseY, maxSpeedLabelX, maxSpeedLabelY, maxSpeedLabelW, maxSpeedLabelH)) {
			hoveredTooltip = TextHelper.translatable("gui.s1mtr.config.auto_max_speed.tooltip");
		} else if (inRect(mouseX, mouseY, perTickLabelX, perTickLabelY, perTickLabelW, perTickLabelH)) {
			hoveredTooltip = TextHelper.translatable("gui.s1mtr.config.placement_per_tick.tooltip");
		} else if (inRect(mouseX, mouseY, trainCullingLabelX, trainCullingLabelY, trainCullingLabelW, trainCullingLabelH)) {
			hoveredTooltip = TextHelper.translatable("gui.s1mtr.config.train_culling.tooltip");
		} else if (inRect(mouseX, mouseY, trainCullingPrecisionLabelX, trainCullingPrecisionLabelY, trainCullingPrecisionLabelW, trainCullingPrecisionLabelH)) {
			hoveredTooltip = TextHelper.translatable("gui.s1mtr.config.train_culling_precision.tooltip");
			if (S1mtrConfig.trainCullingPrecision() >= 4) {
				hoveredTooltip = TextHelper.literal(hoveredTooltip.getString() + "\n" + TextHelper.translatable("gui.s1mtr.config.train_culling_precision.tier4").getString());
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
