package top.s1metro.s1mtr.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Rail;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.s1metro.s1mtr.client.RailSpeedHelper;
import top.s1metro.s1mtr.service.VehicleDelayTracker;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 站台延迟开关门：不改变列车到达/出发时刻与停站总时长，只在原停站时长内调整开门/关门时刻。
 * <p>
 * 以 40s 停站、开门延迟 5s、关门延迟 5s 为例：到站 t=0，开门 t=5，关门 t=35，t=40 准点发车。
 * <ul>
 *   <li>不再延长 {@code PathData.dwellTime}（原 {@code PathDataMixin} 已移除），
 *       时刻表、晚点判定、JCM 倒数器等原版/附属机制看到的停站时间与发车时间保持原样；</li>
 *   <li>不再把关门延迟累加到 {@code sidingDepartureTime}，也不再把延迟登记为“人为损耗”；</li>
 *   <li>开门：压制 MTR 自带的开门调用直到 elapsedDwellTime ≥ 开门延迟，并在其窗口外补调用；</li>
 *   <li>关门：开始关门时刻 = 发车时刻 - 关门延迟 - 关门动画时长（{@link Vehicle#DOOR_MOVE_TIME}）；
 *       在到原定发车时刻前压制 {@code startUp}，避免 MTR 关门冷却结束后提前发车；
 *       到点后再调用原版 {@code startUp} 正常发车。</li>
 * </ul>
 * MTR 关门动画 {@code Vehicle.DOOR_MOVE_TIME = 3200ms}，关门冷却 {@code DOOR_MOVE_TIME + DOOR_DELAY(1000ms) = 4200ms}；
 * 开始关门时刻不晚于「发车时刻 - 4200ms」，保证关门冷却在发车前结束、发车时刻不被后推。
 */
@Mixin(Vehicle.class)
public abstract class VehicleSimulateMixin {

	/** MTR 自带的最早开门时刻（elapsedDwellTime ≥ 1000 才开门）。 */
	private static final long DEFAULT_OPEN_DELAY_MS = 1000L;
	/** MTR 关门冷却中动画结束后的静置时长（Vehicle.DOOR_DELAY，原版为 private 常量 1000ms）。 */
	private static final long DOOR_DELAY_MS = 1000L;
	/** MTR 关门冷却总时长 = 关门动画时长 + 关门后静置时长（Vehicle 内部 doorCooldown 初值 4200ms）。 */
	private static final long DOOR_CLOSE_COOLDOWN_MS = Vehicle.DOOR_MOVE_TIME + DOOR_DELAY_MS;

	private static volatile Method s1mtr$openDoorsMethod;
	private static volatile Method s1mtr$closeDoorsMethod;
	private static volatile Field s1mtr$vehicleExtraDataField;
	private static volatile Field s1mtr$immutablePathField;
	private static volatile Field s1mtr$railProgressField;
	private static volatile Field s1mtr$elapsedDwellTimeField;
	private static volatile Field s1mtr$atoOverrideField;
	private static volatile Field s1mtr$manualCooldownField;
	private static volatile Field s1mtr$deviationField;
	private static volatile boolean s1mtr$fieldsResolved;

	/**
	 * 每 tick 在 simulateStopped 开头（与原版检查 elapsedDwellTime 的时机一致）按延迟窗口
	 * 主动开关门：窗口 [openTime, closeTime) 内保持门开，到 closeTime 后关门。
	 */
	@Inject(method = "simulateStopped", at = @At("HEAD"))
	private void s1mtr$applyDoorTiming(long delta, ObjectArrayList<?> list, int index, CallbackInfo ci) {
		final Vehicle vehicle = (Vehicle) (Object) this;
		s1mtr$resolve();
		if (s1mtr$isManual(vehicle)) {
			return;
		}
		final Rail rail = s1mtr$getCurrentRail(vehicle);
		if (rail == null || !RailSpeedHelper.isPlatform(rail)) {
			return;
		}
		final long openDelay = RailSpeedHelper.getDoorOpenDelay(rail);
		final long closeDelay = RailSpeedHelper.getDoorCloseDelay(rail);
		if (openDelay <= 0 && closeDelay <= 0) {
			return;
		}
		final long dwell = s1mtr$getCurrentDwellTime(vehicle);
		if (dwell <= 0) {
			return;
		}
		final long elapsed = s1mtr$getElapsedDwellTime(vehicle);
		final long openTime = s1mtr$openTime(openDelay);
		final long closeTime = s1mtr$closeTime(dwell, closeDelay);
		final VehicleExtraData data = s1mtr$getExtraData(vehicle);
		if (data == null) {
			return;
		}
		if (elapsed >= openTime && elapsed < closeTime) {
			// 窗口内保持开门（覆盖 MTR 自带 openDoors 窗口之外的情况，如开门延迟大于原版阈值）
			s1mtr$invokeDoor(data, true);
		} else if (closeDelay > 0 && elapsed >= closeTime && elapsed < dwell) {
			// 主动提前关门（关闭后 MTR 的 doorCooldown 开始倒计时，发车前冷却归零）
			s1mtr$invokeDoor(data, false);
		}
	}

	/**
	 * 压制 MTR 自带的 openDoors：只在 [openTime, closeTime) 窗口内放行。
	 */
	@WrapOperation(
			method = "simulateStopped",
			at = @At(value = "INVOKE",
					target = "Lorg/mtr/core/data/VehicleExtraData;openDoors()V")
	)
	private void s1mtr$wrapOpenDoors(VehicleExtraData instance, Operation<Void> originalOp) {
		final Vehicle vehicle = (Vehicle) (Object) this;
		s1mtr$resolve();
		if (s1mtr$isManual(vehicle)) {
			originalOp.call(instance);
			return;
		}
		final Rail rail = s1mtr$getCurrentRail(vehicle);
		if (rail == null || !RailSpeedHelper.isPlatform(rail)) {
			originalOp.call(instance);
			return;
		}
		final long openDelay = RailSpeedHelper.getDoorOpenDelay(rail);
		final long closeDelay = RailSpeedHelper.getDoorCloseDelay(rail);
		if (openDelay <= 0 && closeDelay <= 0) {
			originalOp.call(instance);
			return;
		}
		final long dwell = s1mtr$getCurrentDwellTime(vehicle);
		if (dwell <= 0) {
			// 取不到停站时长时 fail-open，保持原版开门行为
			originalOp.call(instance);
			return;
		}
		final long elapsed = s1mtr$getElapsedDwellTime(vehicle);
		if (elapsed >= s1mtr$openTime(openDelay) && elapsed < s1mtr$closeTime(dwell, closeDelay)) {
			originalOp.call(instance);
		}
	}

	/**
	 * 发车控制：有“关门延迟”时，在到原定发车时刻（elapsedDwellTime ≥ dwellTime）前压制 startUp，
	 * 防止 MTR 在关门冷却结束后提前发车；到点后按原参数正常发车（不再改写 sidingDepartureTime）。
	 */
	@WrapOperation(
			method = "simulateStopped",
			at = @At(value = "INVOKE",
					target = "Lorg/mtr/core/data/Vehicle;startUp(JJ)V")
	)
	private void s1mtr$wrapStartUp(Vehicle instance, long departureIndex, long sidingDepartureTime,
								   Operation<Void> originalOp) {
		final Vehicle vehicle = (Vehicle) (Object) this;
		// 列车开始新一轮运行时清空上一轮累计的人为损耗（侧线限速）
		VehicleDelayTracker.checkRun(vehicle, departureIndex, sidingDepartureTime);
		s1mtr$resolve();
		if (s1mtr$isManual(vehicle)) {
			originalOp.call(instance, departureIndex, sidingDepartureTime);
			return;
		}
		final Rail rail = s1mtr$getCurrentRail(vehicle);
		final long closeDelay = (rail != null && RailSpeedHelper.isPlatform(rail))
				? RailSpeedHelper.getDoorCloseDelay(rail) : 0;
		if (closeDelay <= 0) {
			originalOp.call(instance, departureIndex, sidingDepartureTime);
			return;
		}
		final long dwell = s1mtr$getCurrentDwellTime(vehicle);
		if (dwell <= 0) {
			originalOp.call(instance, departureIndex, sidingDepartureTime);
			return;
		}
		if (s1mtr$getElapsedDwellTime(vehicle) < dwell) {
			// 尚未到原定发车时刻：不发车（门已按 closeTime 提前关闭，等待到点）
			return;
		}
		originalOp.call(instance, departureIndex, sidingDepartureTime);
	}

	/**
	 * 把模组人为引入的延迟(侧线限速)从 MTR 的「追点判定」中剔除。
	 * <p>
	 * 关键点：<b>绝不能改 {@code getTimeAlongRoute}</b>。它除了给 {@code updateDeviation}
	 * 算晚点用，还在 {@code simulate} 里被写入 {@code departureIndex -> timeAlongRoute} 映射，
	 * 那是时刻表/JCM 发车倒数器的数据源。之前给它加 delay 会让倒数器以为列车「提前」到达，
	 * 于是提前开始倒数、倒数到 0 又与真实停站脱节。
	 * <p>
	 * 正确做法：只在 {@code updateDeviation} 算出 {@code deviation} 之后，把人为延迟从
	 * {@code deviation} 字段里扣掉——列车仍按真实时间运行和上报，只是不因运营需要的延迟被判晚点、
	 * 不触发追点加速。
	 */
	@Inject(method = "updateDeviation", at = @At("TAIL"))
	private void s1mtr$excludeArtificialDelayFromDeviation(CallbackInfo ci) {
		final long artificial = VehicleDelayTracker.get(this);
		if (artificial <= 0) {
			return;
		}
		try {
			s1mtr$resolve();
			if (s1mtr$deviationField != null) {
				s1mtr$deviationField.setLong(this, s1mtr$deviationField.getLong(this) - artificial);
			}
		} catch (Exception ignored) {
		}
	}

	/** 开门时刻：配置了延迟用配置值，否则沿用 MTR 自带的 1s。 */
	private static long s1mtr$openTime(long openDelay) {
		return openDelay > 0 ? openDelay : DEFAULT_OPEN_DELAY_MS;
	}

	/**
	 * 关门时刻：
	 * <ul>
	 *   <li>配置了关门延迟：关门延迟指“门完全关闭后到发车前的静置时间”，关门动画本身还需要
	 *       {@link Vehicle#DOOR_MOVE_TIME}，所以开始关门时刻 = 发车时刻 - 关门延迟 - 关门动画时长；
	 *       同时不晚于「发车时刻 - 关门冷却总时长(4.2s)」，保证冷却在发车前结束、发车不延后。</li>
	 *   <li>未配置：沿用 MTR 自带阈值 max(dwell/2, dwell - 4200)。</li>
	 * </ul>
	 */
	private static long s1mtr$closeTime(long dwell, long closeDelay) {
		if (closeDelay > 0) {
			final long custom = dwell - closeDelay - Vehicle.DOOR_MOVE_TIME;
			return Math.min(custom, dwell - DOOR_CLOSE_COOLDOWN_MS);
		}
		return Math.max(dwell / 2, dwell - DOOR_CLOSE_COOLDOWN_MS);
	}

	private static void s1mtr$resolve() {
		if (s1mtr$fieldsResolved) {
			return;
		}
		synchronized (VehicleSimulateMixin.class) {
			if (s1mtr$fieldsResolved) {
				return;
			}
			try {
				s1mtr$vehicleExtraDataField = s1mtr$findField(Vehicle.class, "vehicleExtraData");
				s1mtr$railProgressField = s1mtr$findField(Vehicle.class, "railProgress");
				s1mtr$elapsedDwellTimeField = s1mtr$findField(Vehicle.class, "elapsedDwellTime");
				s1mtr$atoOverrideField = s1mtr$findField(Vehicle.class, "atoOverride");
				s1mtr$manualCooldownField = s1mtr$findField(Vehicle.class, "manualCooldown");
				s1mtr$deviationField = s1mtr$findField(Vehicle.class, "deviation");
				s1mtr$immutablePathField = s1mtr$findField(VehicleExtraData.class, "immutablePath");
				for (Field f : new Field[]{s1mtr$vehicleExtraDataField, s1mtr$railProgressField, s1mtr$elapsedDwellTimeField,
						s1mtr$atoOverrideField, s1mtr$manualCooldownField, s1mtr$deviationField, s1mtr$immutablePathField}) {
					if (f != null) {
						f.setAccessible(true);
					}
				}
				s1mtr$openDoorsMethod = VehicleExtraData.class.getDeclaredMethod("openDoors");
				s1mtr$openDoorsMethod.setAccessible(true);
				s1mtr$closeDoorsMethod = VehicleExtraData.class.getDeclaredMethod("closeDoors");
				s1mtr$closeDoorsMethod.setAccessible(true);
			} catch (Exception ignored) {
			}
			s1mtr$fieldsResolved = true;
		}
	}

	private static void s1mtr$invokeDoor(VehicleExtraData data, boolean open) {
		try {
			final Method m = open ? s1mtr$openDoorsMethod : s1mtr$closeDoorsMethod;
			if (m != null) {
				m.invoke(data);
			}
		} catch (Exception ignored) {
		}
	}

	private static boolean s1mtr$isManual(Vehicle vehicle) {
		try {
			if (s1mtr$atoOverrideField != null && s1mtr$atoOverrideField.getBoolean(vehicle)) {
				return false;
			}
			return s1mtr$manualCooldownField != null && s1mtr$manualCooldownField.getLong(vehicle) > 0;
		} catch (Exception ignored) {
			return false;
		}
	}

	private static VehicleExtraData s1mtr$getExtraData(Vehicle vehicle) {
		try {
			if (s1mtr$vehicleExtraDataField != null) {
				return (VehicleExtraData) s1mtr$vehicleExtraDataField.get(vehicle);
			}
		} catch (Exception ignored) {
		}
		return null;
	}

	private static Rail s1mtr$getCurrentRail(Vehicle vehicle) {
		try {
			final VehicleExtraData data = s1mtr$getExtraData(vehicle);
			if (data == null || s1mtr$immutablePathField == null || s1mtr$railProgressField == null) {
				return null;
			}
			final Object pathObj = s1mtr$immutablePathField.get(data);
			if (!(pathObj instanceof ObjectImmutableList<?> path)) {
				return null;
			}
			final int index = s1mtr$findCurrentPathIndex(path, s1mtr$railProgressField.getDouble(vehicle));
			if (index < 0) {
				return null;
			}
			// 停站时所在站台属于“到达段”（上一段 PathData，与原版取 dwellTime 一致）；
			// 当前段的 rail 是出站后的下一段轨道，通常不是站台轨道，会导致读不到站台延迟配置。
			final Object stopObj = index > 0 ? path.get(index - 1) : path.get(index);
			if (stopObj instanceof PathData stopPathData) {
				final Rail rail = stopPathData.getRail();
				if (rail != null) {
					return rail;
				}
			}
			final Object curObj = path.get(index);
			return curObj instanceof PathData curPathData ? curPathData.getRail() : null;
		} catch (Exception ignored) {
		}
		return null;
	}

	/**
	 * 当前停站的停站时长：与原版 simulateStopped 取值一致，用当前 PathData 前一项的 dwellTime。
	 */
	private static long s1mtr$getCurrentDwellTime(Vehicle vehicle) {
		try {
			final VehicleExtraData data = s1mtr$getExtraData(vehicle);
			if (data == null || s1mtr$immutablePathField == null || s1mtr$railProgressField == null) {
				return 0;
			}
			final Object pathObj = s1mtr$immutablePathField.get(data);
			if (!(pathObj instanceof ObjectImmutableList<?> path)) {
				return 0;
			}
			final int index = s1mtr$findCurrentPathIndex(path, s1mtr$railProgressField.getDouble(vehicle));
			if (index <= 0) {
				return 0;
			}
			final Object prev = path.get(index - 1);
			return prev instanceof PathData prevData ? prevData.getDwellTime() : 0;
		} catch (Exception ignored) {
		}
		return 0;
	}

	/**
	 * 查找当前 PathData 下标。停站时 railProgress 恰好等于当前段 startDistance，也等于上一段 endDistance，
	 * 因此优先匹配 startDistance（取当前段），再按 [startDistance, endDistance) 匹配，最后退回闭区间。
	 */
	private static int s1mtr$findCurrentPathIndex(ObjectImmutableList<?> path, double railProgress) {
		for (int i = 0; i < path.size(); i++) {
			final Object obj = path.get(i);
			if (obj instanceof PathData pathData
					&& Math.abs(railProgress - pathData.getStartDistance()) <= 1.0e-9) {
				return i;
			}
		}
		int fallback = -1;
		for (int i = 0; i < path.size(); i++) {
			final Object obj = path.get(i);
			if (!(obj instanceof PathData pathData)) {
				continue;
			}
			final double start = pathData.getStartDistance();
			final double end = pathData.getEndDistance();
			if (railProgress >= start && railProgress < end) {
				return i;
			}
			if (railProgress >= start && railProgress <= end) {
				fallback = i;
			}
		}
		return fallback;
	}

	private static long s1mtr$getElapsedDwellTime(Vehicle vehicle) {
		try {
			if (s1mtr$elapsedDwellTimeField != null) {
				return s1mtr$elapsedDwellTimeField.getLong(vehicle);
			}
		} catch (Exception ignored) {
		}
		return 0;
	}

	private static Field s1mtr$findField(Class<?> startClass, String fieldName) {
		Class<?> clazz = startClass;
		while (clazz != null) {
			try {
				return clazz.getDeclaredField(fieldName);
			} catch (NoSuchFieldException e) {
				clazz = clazz.getSuperclass();
			}
		}
		return null;
	}
}
