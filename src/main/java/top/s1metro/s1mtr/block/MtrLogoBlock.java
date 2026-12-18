package top.s1metro.s1mtr.block;

import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;

/**
 * MTR Logo 贴片方块：整体只有一个方块面大小（1×1 平面），贴图使用 MTR 原版 logo。
 * <p>
 * 像一个薄贴纸：厚度 1 像素（1/16 格），根据右键点击的面自动贴附到该方块面上（六向）。
 * 轮廓（选择框）为该 1 像素薄片；无碰撞，玩家可穿过。
 */
public class MtrLogoBlock extends Block {

	/** 贴附朝向：贴纸正面（朝外、朝玩家）的法线方向。 */
	public static final DirectionProperty FACING = Properties.FACING;

	/** 水平四向旋转：只用于天花板 / 地面，按放下时的玩家视角决定贴图上边朝向。 */
	public static final Property<Integer> ROTATION = Properties.ROTATION;

	/** 1 像素 = 1/16 格。 */
	private static final double PIXEL = 1.0 / 16.0;

	// 薄片贴在自己格子的「接触面」一侧：朝外可见面是 FACING，接触墙面的那一侧在相反方向。
	// 例：点墙的北面 → 方块放在墙北侧，FACING=NORTH，薄片在本格子的南边（z=1）贴墙。
	private static final VoxelShape SHAPE_NORTH = VoxelShapes.cuboid(0, 0, 1 - PIXEL, 1, 1, 1);
	private static final VoxelShape SHAPE_SOUTH = VoxelShapes.cuboid(0, 0, 0, 1, 1, PIXEL);
	private static final VoxelShape SHAPE_EAST = VoxelShapes.cuboid(0, 0, 0, PIXEL, 1, 1);
	private static final VoxelShape SHAPE_WEST = VoxelShapes.cuboid(1 - PIXEL, 0, 0, 1, 1, 1);
	private static final VoxelShape SHAPE_UP = VoxelShapes.cuboid(0, 0, 0, 1, PIXEL, 1);
	private static final VoxelShape SHAPE_DOWN = VoxelShapes.cuboid(0, 1 - PIXEL, 0, 1, 1, 1);

	public MtrLogoBlock() {
		super(AbstractBlock.Settings.create()
				.mapColor(net.minecraft.block.MapColor.GRAY)
				.strength(0.3F)
				.nonOpaque());
		setDefaultState(getStateManager().getDefaultState()
				.with(FACING, Direction.NORTH)
				.with(ROTATION, 0));
	}

	@Override
	protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
		builder.add(FACING, ROTATION);
	}

	@Override
	public BlockState getPlacementState(ItemPlacementContext ctx) {
		// 像画一样：右键点哪个面就贴哪个面。
		final Direction side = ctx.getSide();
		return getDefaultState().with(FACING, side).with(ROTATION, rotationForPlacement(ctx, side));
	}

	/**
	 * 天花板 / 地面贴片按玩家放下时的水平朝向取四向；墙面贴片忽略旋转（恒 0）。
	 *
	 * <p>天地贴片用独立模型：地面薄片渲染 up 面（UV 正常），天花板薄片渲染 down 面
	 * （UV 预转 180°，使从下方看正立）。blockstate 只叠加 y 旋转、不带 uvlock，
	 * 贴图会真正跟着旋转档走。下面的映射把「玩家面朝的方向」换成对应的 y 旋转档，
	 * 使贴图朝向跟着视角走。</p>
	 */
	private static int rotationForPlacement(ItemPlacementContext ctx, Direction side) {
		if (side != Direction.UP && side != Direction.DOWN) {
			return 0;
		}
		final PlayerEntity player = ctx.getPlayer();
		if (player == null) {
			return 0;
		}
		final Direction look = Direction.fromRotation(player.getYaw());
		if (side == Direction.UP) {
			return switch (look) {
				case NORTH -> 0;
				case EAST -> 1;
				case SOUTH -> 2;
				case WEST -> 3;
				default -> 0;
			};
		}
		return switch (look) {
			case SOUTH -> 0;
			case WEST -> 1;
			case NORTH -> 2;
			case EAST -> 3;
			default -> 0;
		};
	}

	@Override
	public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
		return shapeFor(state.get(FACING));
	}

	@Override
	public VoxelShape getCollisionShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
		// 只作为选择框，不产生碰撞：玩家可穿过贴片。
		return VoxelShapes.empty();
	}

	/** 根据朝向取对应的 1 像素薄片形状。 */
	private static VoxelShape shapeFor(Direction facing) {
		return switch (facing) {
			case DOWN -> SHAPE_DOWN;
			case UP -> SHAPE_UP;
			case NORTH -> SHAPE_NORTH;
			case SOUTH -> SHAPE_SOUTH;
			case WEST -> SHAPE_WEST;
			case EAST -> SHAPE_EAST;
		};
	}
}
