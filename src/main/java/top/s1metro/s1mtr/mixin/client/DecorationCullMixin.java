package top.s1metro.s1mtr.mixin.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import org.mtr.mapping.holder.Direction;
import org.mtr.mapping.mapper.BlockEntityExtension;
import org.mtr.mapping.mapper.DirectionHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.mtr.mod.block.BlockEyeCandy;
import org.mtr.mod.block.BlockPSDAPGDoorBase;
import org.mtr.mod.block.BlockPSDTop;
import org.mtr.mod.block.BlockRailwaySign;
import org.mtr.mod.block.BlockStationNameBase;
import org.mtr.mod.block.IBlock;
import top.s1metro.s1mtr.client.render.DecorationGeometryCache;
import top.s1metro.s1mtr.service.DepthCullingService;
import top.s1metro.s1mtr.service.RenderedGeometryCapture;
import top.s1metro.s1mtr.service.S1mtrConfig;
import top.s1metro.s1mtr.service.TextureWireframeService;
import top.s1metro.s1mtr.service.TrainCullingService;

import java.util.List;

/**
 * MTR 装饰物件（信号机、站牌、站名、PIDS 显示屏、屏蔽门/安全门、时钟等方块实体）遮挡剔除。
 * <p>
 * 所有 MTR 装饰渲染统一经 {@code org.mtr.mapping.mapper.BlockEntityRenderer.render} 的
 * final 方法进入，在此按方块实体做视锥 + 遮挡判定，时间滞回避免闪现。
 * <p>
 * <b>判定盒全部自动生成，不再按渲染器类型硬编码尺寸</b>：
 * <ol>
 *   <li>装饰物件（EyeCandy）的模型几何：{@link DecorationGeometryCache} 分析真实模型顶点；</li>
 *   <li>顶点级自动捕获：{@link RenderedGeometryCapture} 在装饰渲染时记录真实画出的顶点范围，
 *       生成世界 AABB（覆盖门扇滑动、臂板/指针旋转、贴图文字、高站台玻璃尾端等一切真实几何）；</li>
 *   <li>附属模组预制体渲染学习盒：{@link DecorationGeometryCache#s1mtr$getLearnedWorldBox}；</li>
 *   <li>都没有时 fail-open（不剔除），调试层不画任何框/不标注（整格兜底盒不是真实几何，会误导）。</li>
 * </ol>
 * 保留的两个行为门（非几何特调）：APG 玻璃不参与剔除；铁路标牌/站名牌只按真实贴图平面判定。
 */
@Mixin(org.mtr.mapping.mapper.BlockEntityRenderer.class)
public abstract class DecorationCullMixin {

	/** 渲染器类型特征缓存（按类名匹配一次即缓存，懒初始化避免静态初始化代码进入 mixin <clinit>）。 */
	private static volatile java.util.concurrent.ConcurrentHashMap<Class<?>, Traits> s1mtr$traitsCache;

	private static final class Traits {
		final String rendererName;
		/** 不参与本模组剔除/线框的渲染器（APG 玻璃）。 */
		final boolean psdIgnored;
		/** MTR 自带渲染器（几何尺寸有已知上限）；附属模组自定义渲染器为 false。 */
		final boolean knownMtr;

		Traits(String rendererName, boolean psdIgnored, boolean knownMtr) {
			this.rendererName = rendererName;
			this.psdIgnored = psdIgnored;
			this.knownMtr = knownMtr;
		}
	}

	private static Traits s1mtr$traits(Object renderer) {
		final Class<?> type = renderer.getClass();
		java.util.concurrent.ConcurrentHashMap<Class<?>, Traits> cache = s1mtr$traitsCache;
		if (cache == null) {
			cache = new java.util.concurrent.ConcurrentHashMap<>();
			s1mtr$traitsCache = cache;
		}
		Traits traits = cache.get(type);
		if (traits == null) {
			final String name = type.getName();
			// 仅 APG 玻璃不参与本模组剔除/线框
			final boolean psdIgnored = name.contains("RenderAPGGlass");
			// MTR 自带渲染器：几何尺寸有已知上限；附属模组渲染器的模型可能远大于单格
			final boolean knownMtr = name.startsWith("org.mtr.mod.render.");
			traits = new Traits(name, psdIgnored, knownMtr);
			cache.putIfAbsent(type, traits);
		}
		return traits;
	}

	@Inject(
			method = "render(Lorg/mtr/mapping/mapper/BlockEntityExtension;FLnet/minecraft/client/util/math/MatrixStack;"
					+ "Lnet/minecraft/client/render/VertexConsumerProvider;II)V",
			at = @At("HEAD"),
			cancellable = true
	)
	private void s1mtr$cullDecoration(
			BlockEntityExtension blockEntity, float tickDelta, MatrixStack matrices,
			VertexConsumerProvider vertexConsumers, int light, int overlay, CallbackInfo ci
	) {
		if (blockEntity == null) {
			return;
		}
		final boolean hideMode = S1mtrConfig.debugWorldHideMode();
		if (!S1mtrConfig.trainCullingEnabled() && !S1mtrConfig.debugWorldMode()) {
			return;
		}
		BlockPos pos = blockEntity.getPos();
		if (pos == null) {
			return;
		}

		// 只有"动态渲染的贴图/文字"才是本模组要剔的东西，方块基底由原版区块剔除负责：
		//   · 铁路标牌：整块方块/推算面板 AABB 都不是真实模型；
		//   · 站名牌：基底方块以方块模型渲染，只有牌面文字是装饰动态渲染。
		// 这些标为"只按真实贴图平面判定"：有平面就只用平面，没有平面就 fail-open 不剔，
		// 调试层也不再画整格方块框（对定位剔除毫无帮助，只会误导）。
		final boolean planeOnly = blockEntity instanceof BlockRailwaySign.BlockEntity
				|| blockEntity instanceof BlockStationNameBase.BlockEntityBase;

		final int frameSerial = DepthCullingService.get().s1mtr$frameSerial();
		final Traits traits = s1mtr$traits(this);
		// 仅 APG 玻璃不参与本模组剔除/线框
		if (traits.psdIgnored) {
			return;
		}
		// 高转角 PSD 顶盖（带 AIR_LEFT/AIR_RIGHT 且无线路图持久化）连同高玻璃尾部整体交给原版管线：
		// 本模组不登记目标、不捕获、不剔除、不画调试框，避免尾部上方残留判定框。
		if (traits.rendererName.contains("RenderPSDTop")) {
			final net.minecraft.world.World world = MinecraftClient.getInstance().world;
			if (world != null) {
				final net.minecraft.block.BlockState state = world.getBlockState(pos);
				if (state.getBlock() instanceof BlockPSDTop
						&& (state.get(BlockPSDTop.AIR_LEFT.data) || state.get(BlockPSDTop.AIR_RIGHT.data))
						&& state.get(BlockPSDTop.PERSISTENT.data) == BlockPSDTop.EnumPersistent.NONE) {
					return;
				}
			}
		}
		// 先提交上一帧顶点捕获到的真实渲染包围盒（必须在读取判定盒之前）
		RenderedGeometryCapture.s1mtr$commitFrame(frameSerial);

		// 延迟渲染锚点解析用的实际 initialTranslate（与 RenderStationNameBase / RenderEyeCandy 同口径）
		double anchorX = pos.getX() + 0.5;
		double anchorY = pos.getY() + 0.5;
		double anchorZ = pos.getZ() + 0.5;
		// 装饰物件（EyeCandy）：预制体真实渲染几何分析
		double[] modelBox = null;
		boolean unresolvedModel = false;
		if (blockEntity instanceof BlockEyeCandy.BlockEntity eyeCandy) {
			// RenderEyeCandy 初始锚点 = (x+0.5, y, z+0.5)，translate 在变换 lambda 内
			anchorY = pos.getY();
			modelBox = DecorationGeometryCache.s1mtr$getEyeCandyWorldBox(eyeCandy, pos, frameSerial);
			final String modelId = eyeCandy.getModelId();
			unresolvedModel = modelBox == null && modelId != null && !modelId.isEmpty();
		} else if (blockEntity instanceof BlockStationNameBase.BlockEntityBase stationName) {
			// RenderStationNameBase 初始锚点含 entity.yOffset，判定盒跟随手动 Y 偏移
			anchorY = pos.getY() + 0.5 + stationName.yOffset;
		}

		final long targetKey = TrainCullingService.s1mtr$packBlockPos(pos.getX(), pos.getY(), pos.getZ());
		// 目标始终登记：延迟渲染锚点解析（真实几何/贴图归属、渲染学习盒）都依赖它。
		TextureWireframeService.s1mtr$registerTarget(targetKey, anchorX, anchorY, anchorZ, traits.rendererName);
		TextureWireframeService.s1mtr$prune(frameSerial);

		// 判定盒清理：非有限值、退化（点/线）、超大、离锚点过远（错归）的盒一律作废，
		// 否则会在屏幕留下"多余判定线"，也会拿错误几何把整件装饰误剔。
		if (modelBox != null) {
			modelBox = DecorationGeometryCache.s1mtr$sanitizeBox(modelBox, anchorX, anchorY, anchorZ);
		}
		// 顶点级自动捕获的真实渲染世界盒（门扇滑动/臂板转动/指针旋转/贴图文字等全部覆盖）；
		// 含主几何盒与灯/端框等独立配件盒（各自参与判定）
		final double[][] capturedBoxes = RenderedGeometryCapture.s1mtr$getCapturedBoxes(
				targetKey, anchorX, anchorY, anchorZ, frameSerial);
		// 真实渲染学到的模型世界盒（附属模组预制体装饰，如 MSD 接触网：模型伸出方块远大于 1 格）
		final double[] learnedBox = modelBox == null
				? DecorationGeometryCache.s1mtr$sanitizeBox(
						DecorationGeometryCache.s1mtr$getLearnedWorldBox(targetKey), anchorX, anchorY, anchorZ)
				: null;
		// 带模型 ID 却既没解析出模型几何、也还没捕获/学到渲染盒：几何未知，fail-open 不剔除
		if (modelBox == null && capturedBoxes == null && learnedBox == null
				&& blockEntity instanceof BlockEyeCandy.BlockEntity eyeCandy) {
			final String modelId = eyeCandy.getModelId();
			unresolvedModel = modelId != null && !modelId.isEmpty();
		}

		final double[][] boxes;
		final boolean hasRealBox = modelBox != null || capturedBoxes != null || learnedBox != null;
		if (modelBox != null) {
			// 模型真实世界 AABB 优先：俯视时贴图平面不可见但模型伸出方块可见，也不会误剔
			boxes = new double[][]{modelBox};
		} else if (capturedBoxes != null) {
			// 顶点捕获：按该方块实体上一帧真实画出的顶点范围判定（主盒 + 独立配件盒）
			boxes = capturedBoxes;
		} else if (learnedBox != null) {
			// 附属模组预制体：按上一帧真实渲染出的模型世界范围判定
			boxes = new double[][]{learnedBox};
		} else {
			// 真实几何尚未捕获时的判定兜底（调试层不画这个盒；无真实几何时上面会 fail-open 不剔）
			boxes = new double[][]{{
					pos.getX(), pos.getY(), pos.getZ(),
					pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0
			}};
		}

		// 调试线框/贴图采样目标先登记：真实贴图平面（标牌/PIDS/站名/指示贴图等）在渲染阶段截获。
		final boolean wireframe = S1mtrConfig.debugGeometryEnabled();
		// 贴图平面：调试时用于画框，指示牌（planeOnly）非调试时也必须有——它是唯一的真实几何
		final List<double[][]> planes = (wireframe || planeOnly)
				? TextureWireframeService.s1mtr$getPlanes(targetKey) : null;
		final String label;
		if (wireframe) {
			// 标签后缀标明本框来源：m=模型几何 c=顶点捕获 l=渲染学习 p=真实贴图平面
			final char src = modelBox != null ? 'm' : capturedBoxes != null ? 'c' : learnedBox != null ? 'l' : 'p';
			label = "decor " + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "#" + src;
		} else {
			label = null;
		}

		// 深度模式（0 档 + 灰度深度图）：装饰/屏蔽门/动态文字全时剔除（只留世界空间线框），跳过可见性判定；
		// 非深度模式照常按剔除逻辑判定（剔除总开关关闭时仅登记线框、不剔除）。
		final boolean culled;
		if (hideMode) {
			culled = true;
		} else if (S1mtrConfig.trainCullingEnabled()) {
			// 可见性判定：每个判定盒 8 角 + 中心共 9 点，任一盒任一点可见即保留（射线/DDA 模式）；
			// 已采到真实贴图平面的，平面角点同样参与判定（模型本身与贴图任一部分露出都不剔除）。
			// 带 modelId 的装饰模型几何尚未就绪（资源未加载/捕获失败）时 fail-open，绝不拿估算小盒误剔大模型。
			boolean visible = unresolvedModel;
			final boolean hasPlanes = planes != null && !planes.isEmpty();
			// 真实几何未知（既没模型/捕获/学习盒，也没有真实贴图平面）时一律 fail-open 不剔除：
			// 既避免"方块被挡但模型伸出方块仍可见"被误剔，也避免新加载方块首帧拿兜底盒误剔后永远无法捕获。
			if (!visible && !hasRealBox && !hasPlanes) {
				visible = true;
			}
			// 指示牌：只剔除牌面本身。没有采到真实牌面平面时 fail-open 不剔，
			// 绝不拿整块方块/推算面板盒把整个指示牌剔掉。
			if (planeOnly && !hasPlanes) {
				visible = true;
			}
			// 盒子与真实贴图平面取"或"：任一处露出就保留，绝不比旧逻辑更激进地剔除
			// （指示牌跳过 boxes：那些盒不是真实牌面几何）
			if (!visible && !planeOnly) {
				for (double[] box : boxes) {
					if (TrainCullingService.get().s1mtr$isWorldBoxVisible(box[0], box[1], box[2], box[3], box[4], box[5])) {
						visible = true;
						break;
					}
				}
			}
			if (!visible && hasPlanes) {
				outer:
				for (double[][] plane : planes) {
					// 采样 4 角 + 中心 + 4 条边中点：跨多格的标牌/站名可能只有中间一段从遮挡物后露出，
					// 只测角点会把整块可见的标牌判为全遮挡。
					final double mx = (plane[0][0] + plane[2][0]) * 0.5;
					final double my = (plane[0][1] + plane[2][1]) * 0.5;
					final double mz = (plane[0][2] + plane[2][2]) * 0.5;
					final double[][] samples = {
							plane[0], plane[1], plane[2], plane[3],
							{mx, my, mz},
							{(plane[0][0] + plane[1][0]) * 0.5, (plane[0][1] + plane[1][1]) * 0.5, (plane[0][2] + plane[1][2]) * 0.5},
							{(plane[1][0] + plane[2][0]) * 0.5, (plane[1][1] + plane[2][1]) * 0.5, (plane[1][2] + plane[2][2]) * 0.5},
							{(plane[2][0] + plane[3][0]) * 0.5, (plane[2][1] + plane[3][1]) * 0.5, (plane[2][2] + plane[3][2]) * 0.5},
							{(plane[3][0] + plane[0][0]) * 0.5, (plane[3][1] + plane[0][1]) * 0.5, (plane[3][2] + plane[0][2]) * 0.5}
					};
					for (double[] p : samples) {
						if (TrainCullingService.get().s1mtr$isWorldPointVisible(p[0], p[1], p[2])) {
							visible = true;
							break outer;
						}
					}
				}
			}
			culled = TrainCullingService.get().s1mtr$shouldCullStatic(targetKey, visible);
		} else {
			culled = false;
		}

		// 调试线框：只画贴合真实渲染的框。
		// 1) 有真实几何（模型 AABB / 顶点捕获盒 / 渲染学习盒）→ 画这些盒 + 已采到的贴图平面；
		// 2) 没有真实几何但采到了 MTR 渲染的真实贴图平面（PIDS/线路图/站名/任意文字渲染方块）→ 只画真实平面；
		// 3) 两者都没有时不画任何框、不标注（不再回退整格方块盒：整格盒不是真实几何，只会误导）。
		if (wireframe) {
			final boolean hasPlanes = planes != null && !planes.isEmpty();
			if (!planeOnly && hasRealBox) {
				boolean firstBox = true;
				for (double[] box : boxes) {
					// 多盒（屏蔽门幕墙+吊板）只在第一个盒上标注，避免标签重复重叠
					TrainCullingService.get().s1mtr$addDebugBox(
							TrainCullingService.s1mtr$boxCorners(box[0], box[1], box[2], box[3], box[4], box[5]),
							firstBox ? label : "", culled, false);
					firstBox = false;
				}
			}
			if (hasPlanes) {
				boolean first = true;
				for (double[][] plane : planes) {
					// 已画真实本体盒时平面只作补充外框不重复标注；纯平面模式下标注挂到第一个平面。
					final String planeLabel = (!hasRealBox && first) ? label : "";
					first = false;
					TrainCullingService.get().s1mtr$addDebugBox(plane, planeLabel, culled, false);
				}
			}
		}

		if (culled) {
			// RenderPSDAPGDoor.render 开头会调 entity.tick(tickDelta) 推进门开度动画；
			// 取消渲染后必须补上，否则被剔除的电梯门动画会停住。
			if (blockEntity instanceof BlockPSDAPGDoorBase.BlockEntityBase doorEntity) {
				doorEntity.tick(tickDelta);
			}
			ci.cancel();
			return;
		}
		// 即时渲染上下文：原 render 会同步执行，期间 GraphicsHolder.pop 回落到 1 时清理。
		if (wireframe) {
			TextureWireframeService.s1mtr$pushImmediateKey(targetKey);
		}
		if (RenderedGeometryCapture.s1mtr$captureEnabled()) {
			RenderedGeometryCapture.s1mtr$pushImmediate(targetKey, anchorX, anchorY, anchorZ);
		}
	}

}
