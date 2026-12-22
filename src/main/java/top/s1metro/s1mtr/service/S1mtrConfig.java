package top.s1metro.s1mtr.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.lang.management.ManagementFactory;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 模组全局配置。
 * <p>
 * 配置持久化到 {@code config/s1mtr/config.json}。未安装 Mod Menu 时玩家也可直接手改该文件。
 * 启动时由 {@link top.s1metro.s1mtr.S1mtraddon#onInitialize} 加载,缺失或格式错误时回退到默认值。
 */
public final class S1mtrConfig {

	/** 自动速度轨道连接器允许的最高速度(km/h)。连接时推荐速度会被 clamp 到此值。默认 80。 */
	public int autoConnectorMaxSpeed = 80;

	/** 放样时每 tick 最多写入的方块数。性能好的机器可上调,低端机可下调。范围 1-1024,默认 256。 */
	public int placementPerTick = 256;

	/**
	 * 复合构建编辑器的方块预览样式。
	 * <p>
	 * 0 = 平面物品图标(默认);1 = ANTE 风格的立体方块预览。
	 */
	public int compositePreviewStyle = 0;

	/** 实时列车剔除:开启后对视野外的列车进行遮挡剔除,减少 GPU 渲染负载。默认开启。 */
	public boolean trainCullingEnabled = true;

	/**
	 * 实时列车剔除的精细程度:1 = 只检查车厢中心;2 = 额外检查车厢头部和尾部;3 = 头尾各4个角点;4 = 角点外额外8个中央均匀点。
	 * 开启高性能剔除后语义变为剔除分辨率(50% / 58% / 67% / 100%),数字越大越精确。默认1。
	 */
	public int trainCullingPrecision = 1;

	/**
	 * 高性能剔除(BETA):开启后直接用显卡渲染好的当前帧地形深度判断列车遮挡,
	 * 不再逐点发射射线,远距离判定开销大幅下降。与 Sodium/Iris 不兼容(自动回落旧逻辑)。默认关闭。
	 */
	public boolean trainCullingHighPerf = false;

	/**
	 * 调试选项：仅在调试启动时生效（判据见 {@link #debugMode()}），普通启动下配置页不暴露调试页、
	 * 已写入的开关也不起作用。默认关闭。
	 */
	public boolean debugDepthRaw = false;

	/** 调试：MTR 列车以关闭深度测试的线框车厢包围盒形式显示被遮挡的部分。默认关闭。 */
	public boolean debugObstructedWireframe = false;

	/**
	 * 调试：反转渲染。只在列车被地形遮挡的位置穿透渲染红色轮廓，正常线框不再绘制。
	 * 用于直观看到“剔除判定认为被挡住的区域”。默认关闭。
	 */
	public boolean debugInvertRender = false;

	/**
	 * 调试：轮廓模式。非 0 档下列车显示判定实际使用的真实模型部件几何投影轮廓，
	 * 而非估算的 8 角包围盒线框，便于核对判定区域。默认关闭。
	 */
	public boolean debugSilhouetteMode = false;

	/**
	 * 调试精度档位（仅影响调试叠加层）：
	 * 0 = 世界空间模式：线框画在世界内（GPU 深度测试遮挡、统一绿色）；仅在深度模式
	 *     （同时开启灰度深度图）下 MTR 物件全时剔除不渲染，并把世界方块着色为灰度深度；
	 * 1 = 列车 + 装饰/屏蔽门/动态文字贴图判定框，轨道隐藏（默认）；
	 * 2 = 加入轨道指示点与超视角剔除方块；
	 * 3 = 轨道画完整线框（逐段透视 + 遮挡着色）；
	 * 4 = 轨道以弯针（中心线 + 箭头）形式显示。默认 1。
	 */
	public int debugPrecision = 1;

	/**
	 * 调试：自动合并调试文字。开启时远景（>16 格）屏内标签压缩为 more+N、屏外标签按 8 个方向
	 * 汇总为 there has N items here；关闭时所有标签逐条显示。默认开启。
	 */
	public boolean debugAutoMergeLabels = true;

	private static final S1mtrConfig INSTANCE = new S1mtrConfig();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/**
	 * 本次启动是否为调试模式。判据优先用 Smile's Lib Box 的 {@code DebugMode.active()}
	 * （挂 JDWP 或 {@code -Dsmile_libbox.debug=true} 才为真），库缺失时回退到本地 JDWP 检测。
	 */
	private static final boolean DEBUG_ACTIVE = s1mtr$resolveDebugMode();

	private S1mtrConfig() {
	}

	public static S1mtrConfig get() {
		return INSTANCE;
	}

	/** 从 config/s1mtr/config.json 加载;文件不存在或解析失败时保留默认值。 */
	public static void load() {
		final Path path = configPath();
		if (!Files.exists(path)) {
			save();
			return;
		}
		try {
			final String json = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
			final S1mtrConfig parsed = GSON.fromJson(json, S1mtrConfig.class);
			if (parsed != null) {
				INSTANCE.autoConnectorMaxSpeed = clampInt(parsed.autoConnectorMaxSpeed, 1, 1000, 80);
				INSTANCE.placementPerTick = clampInt(parsed.placementPerTick, 1, 1024, 256);
				INSTANCE.compositePreviewStyle = clampInt(parsed.compositePreviewStyle, 0, 1, 0);
				INSTANCE.trainCullingEnabled = parsed.trainCullingEnabled;
				// 旧配置可能存了 5 档(时间性剔除已移除),收敛到 4
				INSTANCE.trainCullingPrecision = parsed.trainCullingPrecision >= 5
						? 4 : clampInt(parsed.trainCullingPrecision, 1, 4, 1);
				INSTANCE.trainCullingHighPerf = parsed.trainCullingHighPerf;
				INSTANCE.debugDepthRaw = parsed.debugDepthRaw;
				INSTANCE.debugObstructedWireframe = parsed.debugObstructedWireframe;
				INSTANCE.debugInvertRender = parsed.debugInvertRender;
				INSTANCE.debugSilhouetteMode = parsed.debugSilhouetteMode;
				INSTANCE.debugPrecision = clampInt(parsed.debugPrecision, 0, 4, 1);
				INSTANCE.debugAutoMergeLabels = parsed.debugAutoMergeLabels;
			}
		} catch (Exception e) {
			top.s1metro.s1mtr.S1mtraddon.LOGGER.warn("无法读取 s1mtr 配置,使用默认值: {}", e.getMessage());
		}
	}

	public static void save() {
		try {
			final Path path = configPath();
			if (!Files.exists(path.getParent())) {
				Files.createDirectories(path.getParent());
			}
			Files.write(path, GSON.toJson(INSTANCE).getBytes(StandardCharsets.UTF_8));
		} catch (IOException e) {
			top.s1metro.s1mtr.S1mtraddon.LOGGER.warn("无法写入 s1mtr 配置: {}", e.getMessage());
		}
	}

	/** 运行时供 PlacementQueue 读取的每 tick 限额(对配置做边界保护)。 */
	public static int placementPerTick() {
		return clampInt(INSTANCE.placementPerTick, 1, 1024, 256);
	}

	/** 运行时供自动连接器读取的最高限速(对配置做边界保护)。 */
	public static int autoConnectorMaxSpeed() {
		return clampInt(INSTANCE.autoConnectorMaxSpeed, 1, 1000, 80);
	}

	/** 复合构建编辑器的方块预览样式:0 = 平面物品图标,1 = 立体方块(ANTE 风格)。 */
	public static int compositePreviewStyle() {
		return clampInt(INSTANCE.compositePreviewStyle, 0, 1, 0);
	}

	/** 实时列车剔除是否开启。 */
	public static boolean trainCullingEnabled() {
		return INSTANCE.trainCullingEnabled;
	}

	/**
	 * 实时列车剔除的精细程度(1-4)。
	 * 未开启高性能剔除时 = 检查点档位;开启后 = 剔除分辨率档位(50%/58%/67%/100%)。
	 */
	public static int trainCullingPrecision() {
		return clampInt(INSTANCE.trainCullingPrecision, 1, 4, 1);
	}

	/** 高性能剔除(BETA)是否开启。 */
	public static boolean trainCullingHighPerf() {
		return INSTANCE.trainCullingHighPerf;
	}

	/**
	 * 调试模式是否开启。只在调试启动（挂 JDWP 或 {@code -Dsmile_libbox.debug=true}）时开启，
	 * 不受 config.json 控制；非调试启动下所有调试项（/s1ray、线框、灰度深度等）均禁用。
	 */
	public static boolean debugMode() {
		return DEBUG_ACTIVE;
	}

	/** 调试：是否灰度渲染原始深度缓冲。 */
	public static boolean debugDepthRaw() {
		return INSTANCE.debugDepthRaw;
	}

	/** 调试：是否以无深度线框显示被遮挡的车厢。 */
	public static boolean debugObstructedWireframe() {
		return INSTANCE.debugObstructedWireframe;
	}

	/** 调试：反转渲染（只画被遮红色轮廓，正常线框关闭）。 */
	public static boolean debugInvertRender() {
		return INSTANCE.debugInvertRender;
	}

	/** 调试：轮廓模式（列车按真实判定几何投影绘制，而非估算8角盒）。 */
	public static boolean debugSilhouetteMode() {
		return INSTANCE.debugSilhouetteMode;
	}

	/** 调试：自动合并调试文字（远景 more+N / 屏外方向汇总 there has N items here）。 */
	public static boolean debugAutoMergeLabels() {
		return debugMode() && INSTANCE.debugAutoMergeLabels;
	}

	/**
	 * HUD 调试覆盖层是否需要列车/轨道/装饰的几何快照。
	 * 线框、反转轮廓、轮廓模式三者任一开启就必须登记盒数据。
	 */
	public static boolean debugGeometryEnabled() {
		return debugMode()
				&& (INSTANCE.debugObstructedWireframe || INSTANCE.debugInvertRender || INSTANCE.debugSilhouetteMode);
	}

	/** HUD 灰度深度底图：同样受调试模式总闸门约束。 */
	public static boolean debugDepthOverlayEnabled() {
		return debugMode() && INSTANCE.debugDepthRaw;
	}

	/** 调试精度（0-4）：0=世界空间线框（深度模式下全时剔除），1=只列车，2=轨道点+超视角剔除指示，3=完整线框，4=弯针。 */
	public static int debugPrecision() {
		return clampInt(INSTANCE.debugPrecision, 0, 4, 1);
	}

	/**
	 * 0 档世界空间诊断模式是否生效：需要遮挡线框总开关打开（线框数据由它登记）。
	 * 该模式下 HUD 不再画逐点采样线框，线框改在世界渲染阶段按真实深度测试绘制，
	 * MTR 物件全时剔除，只留线框骨架。
	 */
	public static boolean debugWorldMode() {
		return debugMode() && debugPrecision() == 0 && debugObstructedWireframe();
	}

	/**
	 * 0 档 + 灰度深度图（深度模式）：MTR 物件（车厢/转向架/轨道/装饰/屏蔽门/动态文字/连接器）
	 * 全时剔除不渲染，只留世界空间线框；非深度模式下物件照常按剔除逻辑渲染。
	 * <p>
	 * 属于剔除行为，受总开关 {@link #trainCullingEnabled()} 约束：总开关关闭时照常渲染。
	 */
	public static boolean debugWorldHideMode() {
		return debugMode() && trainCullingEnabled() && debugPrecision() == 0 && debugDepthRaw();
	}

	/**
	 * 0 档 + 灰度深度开关：启用原版核心着色器（资源包内 s1mtr_depth_gray）输出方块灰度深度。
	 * 不依赖线框总开关单独生效；0 档下 HUD 不再贴灰度深度图，改由世界方块着色呈现。
	 */
	public static boolean debugDepthShaderMode() {
		return debugMode() && debugPrecision() == 0 && debugDepthRaw();
	}

	private static int clampInt(int value, int min, int max, int fallback) {
		if (value < min || value > max) {
			return fallback;
		}
		return value;
	}

	/** 调试模式判据：优先用 Libbox 的 {@code DebugMode.active()}，库缺失时回退本地 JDWP 检测。 */
	private static boolean s1mtr$resolveDebugMode() {
		try {
			// 反射调用：常量池不出现 smile_libbox 类型，dev 缺库时不会解析失败。
			final Class<?> cls = Class.forName("smile_libbox.api.DebugMode");
			final Object active = cls.getMethod("active").invoke(null);
			if (active instanceof Boolean value) {
				return value;
			}
		} catch (Throwable ignored) {
			// 未安装 Libbox（或旧版库无 DebugMode）时回退
		}
		return s1mtr$detectIdeDebugger();
	}

	/** 检测 JVM 是否以调试模式启动（IDEA/Eclipse 等 IDE 通常会传入 -agentlib:jdwp= 或 -Xrunjdwp 参数）。 */
	private static boolean s1mtr$detectIdeDebugger() {
		try {
			List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
			for (String arg : args) {
				if (arg.contains("jdwp") || arg.contains("Xdebug")) {
					return true;
				}
			}
		} catch (Exception ignored) {
		}
		return false;
	}

	private static Path configPath() {
		return FabricLoader.getInstance().getConfigDir().resolve("s1mtr").resolve("config.json");
	}
}
