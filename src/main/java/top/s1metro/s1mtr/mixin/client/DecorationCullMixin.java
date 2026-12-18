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
import org.mtr.mod.block.BlockRailwaySign;
import org.mtr.mod.block.BlockStationNameBase;
import org.mtr.mod.block.IBlock;
import top.s1metro.s1mtr.client.render.DecorationGeometryCache;
import top.s1metro.s1mtr.client.render.DecorationMovableGeometry;
import top.s1metro.s1mtr.service.DepthCullingService;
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
 * <b>真实渲染位置</b>：MTR 装饰模型的锚点是方块中心 {@code pos + 0.5}（见
 * {@code RenderPSDAPGDoor.render} 里 {@code new StoredMatrixTransformations(pos.x+0.5, ...)}），
 * 模型再沿朝向旋转、按类型延伸到方块外。旧实现用方块 AABB {@code pos .. pos+1} 的 8 角判定，
 * 采样点全落在方块边缘，门板/文字平面伸到方块外或缩在中心时会被墙面误判为全遮挡——
 * 表现为"按方块边缘剔除而非真实模型位置"。这里改为以真实锚点为中心、按渲染器类型的
 * 实际模型尺寸构造包围盒，采样点落在模型真实占据的空间里。
 * <p>
 * 各类型的半尺寸（格）按 MTR 模型用途给出，宁可略大（多渲染）也不误剔屏幕边缘仍可见的部件。
 * <p>
 * PSD 家族（屏蔽门/安全门/电梯门/APG 玻璃/普通顶盖）不再用估算盒：只保留玻璃尾端高转角的
 * 3 格高整箱剔除（{@link DecorationMovableGeometry}），其余 PSD 渲染器直接放行不管理。
 * 装饰物件（EyeCandy）等通过 MTR 渲染自定义模型的内容，由 {@link DecorationGeometryCache}
 * 动态分析真实模型顶点生成判定盒，几何未就绪时 fail-open。
 */
@Mixin(org.mtr.mapping.mapper.BlockEntityRenderer.class)
public abstract class DecorationCullMixin {

	/** 渲染器类型特征缓存（按类名匹配一次即缓存，懒初始化避免静态初始化代码进入 mixin <clinit>）。 */
	private static volatile java.util.concurrent.ConcurrentHashMap<Class<?>, Traits> s1mtr$traitsCache;

	private static final class Traits {
		final double[] half;
		final boolean flatPanel;
		final String rendererName;
		/** 可动部件渲染器类型（{@link DecorationMovableGeometry} 的 KIND_*；0=无）。 */
		final int movableKind;
		/** PSD 家族中除玻璃尾端高转角、电梯门外一律不管的渲染器（APG 玻璃）。 */
		final boolean psdIgnored;

		Traits(double[] half, boolean flatPanel, String rendererName, int movableKind, boolean psdIgnored) {
			this.half = half;
			this.flatPanel = flatPanel;
			this.rendererName = rendererName;
			this.movableKind = movableKind;
			this.psdIgnored = psdIgnored;
		}
	}

	/**
	 * 取渲染器类型特征（旧实现每帧每个装饰方块都做多次 Class.getName + contains 并 new double[3]，
	 * 场景装饰多时成为持续 GC 来源）。
	 */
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
			final double[] half;
			// 屏蔽门/安全门：门体高 2 格，沿轨道方向每格一节（模型 36×18 像素等）
			if (name.contains("RenderPSDAPGDoor") || name.contains("RenderPSDTop") || name.contains("RenderAPGGlass")) {
				half = new double[] {0.6, 1.0, 0.6};
			} else if (name.contains("RenderStationName") || name.contains("RenderPIDS")
					|| name.contains("RenderRailwaySign") || name.contains("RenderRoute")
					|| name.contains("RenderClock")) {
				// 站名 / PIDS / 路线牌 / 铁路牌 / 时钟：文字或贴图平面，贴墙展开，覆盖略超出方块
				half = new double[] {0.5, 0.6, 0.5};
			} else if (name.contains("RenderSignal")) {
				// 信号灯（含臂板信号机）：竖直灯柱较高
				half = new double[] {0.5, 0.9, 0.5};
			} else {
				// 其余装饰（电梯面板/按钮、发车钥匙机等）：默认覆盖整个方块
				half = new double[] {0.5, 0.5, 0.5};
			}
			final boolean flatPanel = name.contains("RenderStationName") || name.contains("RenderPIDS")
					|| name.contains("RenderRailwaySign") || name.contains("RenderRoute")
					|| name.contains("RenderClock");
			// 含可动部件的渲染器：按动画实时几何算判定盒（静态方块本体交给原版剔除）
			final int movableKind;
			if (name.contains("RenderSignalSemaphore")) {
				movableKind = DecorationMovableGeometry.KIND_SEMAPHORE;
			} else if (name.contains("RenderClock")) {
				movableKind = DecorationMovableGeometry.KIND_CLOCK;
			} else if (name.contains("RenderDriverKeyDispenser")) {
				movableKind = DecorationMovableGeometry.KIND_KEY_DISPENSER;
			} else if (name.contains("RenderPSDTop")) {
				movableKind = DecorationMovableGeometry.KIND_PSD_TOP;
			} else if (name.contains("RenderPSDAPGDoor")) {
				// 仅电梯门（type 3/4）按真实门扇模型建盒；PSD/APG 门（0/1/2）在入口处直接放行
				movableKind = DecorationMovableGeometry.KIND_LIFT_DOOR;
			} else if (name.contains("RenderLiftPanel")) {
				movableKind = DecorationMovableGeometry.KIND_LIFT_PANEL;
			} else if (name.contains("RenderLiftButtons")) {
				movableKind = DecorationMovableGeometry.KIND_LIFT_BUTTONS;
			} else {
				movableKind = DecorationMovableGeometry.KIND_NONE;
			}
			// PSD 家族：APG 玻璃不参与本模组剔除/线框；RenderPSDAPGDoor 仅电梯门（type 3/4）处理
			final boolean psdIgnored = name.contains("RenderAPGGlass");
			traits = new Traits(half, flatPanel, name, movableKind, psdIgnored);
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

		// 多格铁路标牌（指示牌）：只有一端保存了内容，另一端 BE 的 signIds 全空、渲染器不画任何东西；
		// 有内容的一端由 RenderRailwaySign 绘制整块 0.5*length 宽的标牌，判定盒必须覆盖整块标牌。
		final double[] signBox;
		if (blockEntity instanceof BlockRailwaySign.BlockEntity signEntity) {
			final String[] signIds = signEntity.getSignIds();
			boolean hasSign = false;
			if (signIds != null) {
				for (String signId : signIds) {
					if (signId != null && !signId.isEmpty()) {
						hasSign = true;
						break;
					}
				}
			}
			if (!hasSign) {
				// 空端不渲染任何模型/贴图：不参与剔除、不登记调试线框（避免多出一个误导性的估算立方体）
				return;
			}
			signBox = s1mtr$railwaySignBox(signEntity, pos);
		} else {
			signBox = null;
		}

		final int frameSerial = DepthCullingService.get().s1mtr$frameSerial();
		final Traits traits = s1mtr$traits(this);
		// PSD 家族：APG 玻璃、屏蔽门/安全门（type 0/1/2）一律不管，只处理电梯门（type 3/4）
		if (traits.psdIgnored) {
			return;
		}
		if (traits.movableKind == DecorationMovableGeometry.KIND_LIFT_DOOR) {
			final int doorType = ((PSDAPGDoorRenderAccessor) (Object) this).s1mtr$getDoorType();
			if (doorType != 3 && doorType != 4) {
				return;
			}
		}
		// 装饰方块中的可动部件（信号机臂板/钟针/钥匙机）与屏蔽门高转角按当前状态算世界判定盒（可多个）；
		// 返回空数组表示该方块实体本帧不绘制任何内容，直接跳过。
		final double[][] movableBoxes = DecorationMovableGeometry.s1mtr$getMovableBoxes(blockEntity, this, traits.movableKind);
		if (traits.movableKind == DecorationMovableGeometry.KIND_PSD_TOP && movableBoxes == null) {
			// 普通 RenderPSDTop（非玻璃尾端高转角）：不再管理
			return;
		}
		if (traits.movableKind == DecorationMovableGeometry.KIND_LIFT_DOOR && movableBoxes == null) {
			// 异常兜底：电梯门几何不可用时不拿默认估算盒误剔
			return;
		}
		if (movableBoxes != null && movableBoxes.length == 0) {
			return;
		}
		// 真实渲染包围盒：默认中心 = pos + 0.5（MTR 锚点），半尺寸按渲染器类型
		final double[] half = traits.half;
		double cx = pos.getX() + 0.5;
		double cy = pos.getY() + 0.5;
		double cz = pos.getZ() + 0.5;
		// 延迟渲染锚点解析用的实际 initialTranslate（与 RenderStationNameBase / RenderEyeCandy 同口径）
		double anchorX = cx;
		double anchorY = cy;
		double anchorZ = cz;
		// 装饰物件（EyeCandy）：手动 translate 偏移跟随 + 预制体真实渲染几何分析
		double[] modelBox = null;
		boolean unresolvedModel = false;
		if (blockEntity instanceof BlockEyeCandy.BlockEntity eyeCandy) {
			// RenderEyeCandy 初始锚点 = (x+0.5, y, z+0.5)，translate 在变换 lambda 内
			anchorY = pos.getY();
			cx += eyeCandy.getTranslateX();
			cy = pos.getY() + eyeCandy.getTranslateY() + 0.5;
			cz += eyeCandy.getTranslateZ();
			modelBox = DecorationGeometryCache.s1mtr$getEyeCandyWorldBox(eyeCandy, pos, frameSerial);
			final String modelId = eyeCandy.getModelId();
			unresolvedModel = modelBox == null && modelId != null && !modelId.isEmpty();
		} else if (blockEntity instanceof BlockStationNameBase.BlockEntityBase stationName) {
			// RenderStationNameBase 初始锚点含 entity.yOffset，判定盒跟随手动 Y 偏移
			anchorY = pos.getY() + 0.5 + stationName.yOffset;
			cy = anchorY;
		}
		final double[][] boxes;
		if (modelBox != null) {
			// 模型真实世界 AABB 优先：俯视时贴图平面不可见但模型伸出方块可见，也不会误剔
			boxes = new double[][]{modelBox};
		} else if (signBox != null) {
			// 多格铁路标牌按整块面板 AABB 判定（关闭调试线框时也生效，避免只按 BE 所在 1 格误剔）
			boxes = new double[][]{signBox};
		} else if (movableBoxes != null) {
			// 可动部件/屏蔽门顶盖按实时位置判定（门扇滑开/臂板转动/指针旋转后仍贴合真实渲染位置）
			boxes = movableBoxes;
		} else {
			boxes = new double[][]{{
					cx - half[0], cy - half[1], cz - half[2],
					cx + half[0], cy + half[1], cz + half[2]
			}};
		}

		// 调试线框/贴图采样目标先登记：真实贴图平面（标牌/PIDS/站名/指示贴图等）在渲染阶段截获，
		// 本帧还没采到时用估算的锚点包围盒兜底。
		final long targetKey = TrainCullingService.s1mtr$packBlockPos(pos.getX(), pos.getY(), pos.getZ());
		final boolean wireframe = S1mtrConfig.debugGeometryEnabled();
		final String label;
		final List<double[][]> planes;
		if (wireframe) {
			label = "decor " + pos.getX() + "," + pos.getY() + "," + pos.getZ();
			TextureWireframeService.s1mtr$registerTarget(targetKey, anchorX, anchorY, anchorZ, traits.rendererName);
			TextureWireframeService.s1mtr$prune(frameSerial);
			// 可动部件/屏蔽门顶盖已有按实时几何计算的判定盒，不再用上一帧的贴图平面缓存
			planes = movableBoxes != null ? null : TextureWireframeService.s1mtr$getPlanes(targetKey);
		} else {
			// 非调试时无需构造标签字符串/查询贴图平面
			label = null;
			planes = null;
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
			if (!visible) {
				for (double[] box : boxes) {
					if (TrainCullingService.get().s1mtr$isWorldBoxVisible(box[0], box[1], box[2], box[3], box[4], box[5])) {
						visible = true;
						break;
					}
				}
			}
			if (!visible && planes != null && !planes.isEmpty()) {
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

		// 调试线框：立体装饰（EyeCandy/门/信号灯等）始终画本体包围盒 + 真实贴图平面外框；
		// 纯平面渲染器（标牌/站名/PIDS 等）采到真实平面后只画真实平面，不再叠方块估算盒；
		// 尚未采到平面时全部回退到估算锚点盒兜底。
		if (wireframe) {
			final boolean hasPlanes = planes != null && !planes.isEmpty();
			final boolean flatPanel = traits.flatPanel;
			if (!(flatPanel && hasPlanes)) {
				boolean firstBox = true;
				for (double[] box : boxes) {
					// 多盒（屏蔽门幕墙+吊板）只在第一个盒上标注，避免标签重复重叠
					TrainCullingService.get().s1mtr$addDebugBox(
							TrainCullingService.s1mtr$boxCorners(box[0], box[1], box[2], box[3], box[4], box[5]),
							firstBox ? label : "", culled, false);
					firstBox = false;
				}
			}
			if (planes != null) {
				boolean first = true;
				for (double[][] plane : planes) {
					// 只有绘制了本体盒时才用空 label 避免重复标注；纯平面模式下标注挂到第一个平面。
					final String planeLabel = (flatPanel && first) ? label : "";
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
	}

	/**
	 * 多格铁路标牌（指示牌）整块面板的世界 AABB。
	 * <p>
	 * 标牌方块实体只挂在其中一端，但 {@code RenderRailwaySign} 用锚点
	 * {@code (pos+0.5, pos.y+0.53125, pos+0.5)}，依次
	 * {@code rotateY(-facing.asRotation()) → rotateZ(180°) → translate(getXStart()/16-0.5, 0, -0.0625-2*SMALL_OFFSET)}
	 * 绘制局部 {@code x∈[0, 0.5*length]、y∈[0, 0.5]} 的整块面板（跨多格）。
	 * 这里按同一变换求面板 4 角世界坐标，合并标牌框/立柱高度（y..y+1）并加板厚裕量。
	 * 不依赖调试贴图采样，关闭调试线框时同样按整块标牌剔除。
	 */
	private static double[] s1mtr$railwaySignBox(BlockRailwaySign.BlockEntity sign, BlockPos pos) {
		try {
			final org.mtr.mapping.holder.World world = sign.getWorld2();
			final org.mtr.mapping.holder.BlockState state = world != null
					? world.getBlockState(sign.getPos2()) : sign.getCachedState2();
			if (state == null) {
				return null;
			}
			final Object data = state.getBlock().data;
			if (!(data instanceof BlockRailwaySign block)) {
				return null;
			}
			final Direction facing = IBlock.getStatePropertySafe(state, DirectionHelper.FACING);
			final double rad = Math.toRadians(-(facing == null ? 0.0F : facing.asRotation()));
			final double cos = Math.cos(rad);
			final double sin = Math.sin(rad);
			final double halfLen = 0.5 * block.length;
			final double xStart = block.getXStart() / 16.0 - 0.5;
			// translate 的 z 与面板自身 lz 相加后的净偏移（SMALL_OFFSET = 0.05/16，MTR 用 SMALL_OFFSET * 2）
			final double zOffset = -0.0625 - 0.05F / 16.0 * 2.0;
			final double ax = pos.getX() + 0.5;
			final double ay = pos.getY() + 0.53125;
			final double az = pos.getZ() + 0.5;
			double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
			double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
			for (int i = 0; i < 4; i++) {
				final double lx = (i & 1) == 0 ? 0.0 : halfLen;
				final double ly = (i & 2) == 0 ? 0.0 : 0.5;
				// translate → rotateZ(180°)（x/y 取反，z 不变）
				final double qx = -(lx + xStart);
				final double qy = -ly;
				// rotateY(-rot)：x' = x cos + z sin，z' = -x sin + z cos
				final double x = ax + qx * cos + zOffset * sin;
				final double y = ay + qy;
				final double z = az - qx * sin + zOffset * cos;
				if (x < minX) minX = x;
				if (x > maxX) maxX = x;
				if (y < minY) minY = y;
				if (y > maxY) maxY = y;
				if (z < minZ) minZ = z;
				if (z > maxZ) maxZ = z;
			}
			// 板厚/框体横向裕量
			final double pad = 0.15;
			minX -= pad;
			maxX += pad;
			minZ -= pad;
			maxZ += pad;
			// 并入标牌框与端柱的整格高度（模型占用 y..y+1）
			minY = Math.min(minY, pos.getY());
			maxY = Math.max(maxY, pos.getY() + 1.0);
			return new double[]{minX, minY, minZ, maxX, maxY, maxZ};
		} catch (Throwable ignored) {
			return null;
		}
	}
}
