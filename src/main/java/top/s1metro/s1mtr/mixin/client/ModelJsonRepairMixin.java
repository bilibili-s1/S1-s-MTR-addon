package top.s1metro.s1mtr.mixin.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.minecraft.client.render.model.json.JsonUnbakedModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import smile_libbox.api.notify.Notifications;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.EnumSet;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 第三方模组非法模型 JSON 的载入期容错。
 * <p>
 * 资源重载卡住 / 日志刷屏的根因有四类，全部汇聚到 {@code JsonUnbakedModel.deserialize(Reader)}：
 * <ul>
 *   <li>空文件（如 aft_fabroads:block/smart_pillar）→ {@code JSON data was null or empty}</li>
 *   <li>元素面是空对象 {@code {}}（yuushya 的一批 hitbox 模型）→ {@code Missing texture, expected to find a string}</li>
 *   <li>parent / 纹理路径含非法字符（jqcity 的 {@code jsd_(1)}）→ {@code Non [a-z0-9/._-] character}</li>
 *   <li>rotation.angle 非 45 的倍数（crab_city_facilities 的 Blockbench 1.21 导出）→ {@code Invalid rotation}</li>
 * </ul>
 * 修复发生在反序列化前；正常模型只多一次字符串读取，不产生额外 Gson 解析开销。
 * 无法加载、或修复后显示可能与原模型不一致的情况，会通过 Smile's Lib Box 弹红色动态消息。
 */
@Mixin(JsonUnbakedModel.class)
public abstract class ModelJsonRepairMixin {

	/** 空文件替换成最小合法模型：无 parent、无元素，渲染为 missing model。 */
	private static final String EMPTY_MODEL = "{}";

	/** 原版 ModelElement rotate() 接受的唯一角度值。 */
	private static final double[] VALID_ANGLES = {-45.0, -22.5, 0.0, 22.5, 45.0};

	private static final Pattern ANGLE_PATTERN = Pattern.compile("\"angle\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
	private static final Pattern EMPTY_FACE_PATTERN = Pattern.compile(":\\s*\\{\\s*\\}");

	/** 同类告警的冷却时间，避免资源重载时刷屏。 */
	private static final long WARN_COOLDOWN_MS = 15_000L;
	private static final long[] LAST_WARN_MS = new long[RepairFlag.values().length];

	private enum RepairFlag {
		EMPTY("空模型 JSON，已回退空模型"),
		PARSE_FAILED("模型 JSON 语法错误，已回退空模型"),
		NON_OBJECT("模型 JSON 根节点非对象，已回退空模型"),
		IDENTIFIER_CLEANED("资源路径含非法字符，已清理，显示可能不同"),
		FACE_TEXTURE_MISSING("模型面缺纹理，已用 #missing，显示可能不同"),
		ANGLE_SNAPPED("旋转角非法，已吸附到合法档位，显示可能不同");

		final String message;

		RepairFlag(String message) {
			this.message = message;
		}
	}

	@ModifyVariable(
			method = "deserialize(Ljava/io/Reader;)Lnet/minecraft/client/render/model/json/JsonUnbakedModel;",
			at = @At("HEAD"),
			argsOnly = true,
			index = 0
	)
	private static Reader s1mtr$repairModelJson(Reader reader) {
		if (reader == null) {
			return reader;
		}
		String raw = s1mtr$readAll(reader);
		if (raw == null) {
			return reader;
		}

		EnumSet<RepairFlag> flags = EnumSet.noneOf(RepairFlag.class);
		String text = raw.trim();
		if (text.isEmpty() || text.equals("null")) {
			flags.add(RepairFlag.EMPTY);
			s1mtr$notify(flags);
			return new StringReader(EMPTY_MODEL);
		}

		// 快速路径：三类可修问题都有明确的文本特征，未命中就直接交给原版解析。
		boolean suspicious = text.indexOf('(') >= 0 || text.indexOf(')') >= 0
				|| EMPTY_FACE_PATTERN.matcher(text).find()
				|| s1mtr$hasInvalidAngle(text);
		if (!suspicious) {
			return new StringReader(raw);
		}

		JsonElement parsed;
		try {
			parsed = JsonParser.parseString(text);
		} catch (JsonParseException e) {
			flags.add(RepairFlag.PARSE_FAILED);
			s1mtr$notify(flags);
			return new StringReader(EMPTY_MODEL);
		}
		if (parsed == null || !parsed.isJsonObject()) {
			flags.add(RepairFlag.NON_OBJECT);
			s1mtr$notify(flags);
			return new StringReader(EMPTY_MODEL);
		}

		JsonObject root = parsed.getAsJsonObject();
		s1mtr$repairIdentifiers(root, flags);
		s1mtr$repairFaces(root, flags);
		s1mtr$repairAngles(root, flags);
		s1mtr$notify(flags);
		return new StringReader(root.toString());
	}

	/** 完整读取 Reader；IOException 时返回 null，调用方保留原 Reader。 */
	private static String s1mtr$readAll(Reader reader) {
		try {
			StringBuilder sb = new StringBuilder();
			char[] buf = new char[8192];
			int n;
			while ((n = reader.read(buf)) != -1) {
				sb.append(buf, 0, n);
			}
			return sb.toString();
		} catch (IOException e) {
			return null;
		}
	}

	/** 文本层面快速检测是否存在非法 angle，避免对正常模型做 Gson 解析。 */
	private static boolean s1mtr$hasInvalidAngle(String text) {
		Matcher m = ANGLE_PATTERN.matcher(text);
		while (m.find()) {
			try {
				double value = Double.parseDouble(m.group(1));
				if (Math.abs(value - s1mtr$nearestValidAngle(value)) > 1e-6) {
					return true;
				}
			} catch (NumberFormatException ignored) {
				// 数字格式异常交由后续 Gson 解析处理。
			}
		}
		return false;
	}

	/** 清理 parent 与 textures 中的 identifier 路径：删除 [a-z0-9/._-] 之外的字符。 */
	private static void s1mtr$repairIdentifiers(JsonObject root, EnumSet<RepairFlag> flags) {
		s1mtr$cleanIdentifierField(root, "parent", flags);

		JsonElement textures = root.get("textures");
		if (textures == null || !textures.isJsonObject()) {
			return;
		}
		for (Map.Entry<String, JsonElement> entry : textures.getAsJsonObject().entrySet()) {
			JsonElement value = entry.getValue();
			if (value.isJsonPrimitive() && value.getAsString().indexOf(':') >= 0) {
				String original = value.getAsString();
				String cleaned = s1mtr$cleanIdentifier(original);
				if (!cleaned.equals(original)) {
					entry.setValue(new JsonPrimitive(cleaned));
					flags.add(RepairFlag.IDENTIFIER_CLEANED);
				}
			}
		}
	}

	private static void s1mtr$cleanIdentifierField(JsonObject object, String key, EnumSet<RepairFlag> flags) {
		JsonElement value = object.get(key);
		if (value == null || !value.isJsonPrimitive()) {
			return;
		}
		String original = value.getAsString();
		if (original.indexOf(':') < 0) {
			return;
		}
		String cleaned = s1mtr$cleanIdentifier(original);
		if (!cleaned.equals(original)) {
			object.addProperty(key, cleaned);
			flags.add(RepairFlag.IDENTIFIER_CLEANED);
		}
	}

	private static String s1mtr$cleanIdentifier(String identifier) {
		int colon = identifier.indexOf(':');
		if (colon < 0) {
			return identifier;
		}
		StringBuilder sb = new StringBuilder(identifier.length());
		for (int i = 0; i < identifier.length(); i++) {
			char c = identifier.charAt(i);
			if (i == colon || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
					|| c == '/' || c == '.' || c == '_' || c == '-') {
				sb.append(c);
			}
		}
		return sb.toString();
	}

	/** 空 face 对象补 texture=#missing，原版才能通过 ModelElementFace 反序列化。 */
	private static void s1mtr$repairFaces(JsonObject root, EnumSet<RepairFlag> flags) {
		JsonElement elements = root.get("elements");
		if (elements == null || !elements.isJsonArray()) {
			return;
		}
		for (JsonElement element : elements.getAsJsonArray()) {
			if (!element.isJsonObject()) {
				continue;
			}
			JsonElement faces = element.getAsJsonObject().get("faces");
			if (faces == null || !faces.isJsonObject()) {
				continue;
			}
			for (Map.Entry<String, JsonElement> face : faces.getAsJsonObject().entrySet()) {
				JsonElement value = face.getValue();
				if (value.isJsonObject() && !value.getAsJsonObject().has("texture")) {
					value.getAsJsonObject().addProperty("texture", "#missing");
					flags.add(RepairFlag.FACE_TEXTURE_MISSING);
				}
			}
		}
	}

	/** 非法 rotation.angle 吸附到最近的合法值（-44 → -45）。 */
	private static void s1mtr$repairAngles(JsonObject root, EnumSet<RepairFlag> flags) {
		JsonElement elements = root.get("elements");
		if (elements == null || !elements.isJsonArray()) {
			return;
		}
		for (JsonElement element : elements.getAsJsonArray()) {
			if (!element.isJsonObject()) {
				continue;
			}
			JsonElement rotation = element.getAsJsonObject().get("rotation");
			if (rotation == null || !rotation.isJsonObject()) {
				continue;
			}
			JsonObject rot = rotation.getAsJsonObject();
			JsonElement angle = rot.get("angle");
			if (angle == null || !angle.isJsonPrimitive()) {
				continue;
			}
			try {
				double value = angle.getAsDouble();
				double nearest = s1mtr$nearestValidAngle(value);
				if (Math.abs(value - nearest) > 1e-6) {
					rot.addProperty("angle", nearest);
					flags.add(RepairFlag.ANGLE_SNAPPED);
				}
			} catch (NumberFormatException ignored) {
				// 非数字 angle 保持原样，交由原版报错。
			}
		}
	}

	private static double s1mtr$nearestValidAngle(double value) {
		double nearest = VALID_ANGLES[0];
		double minDiff = Double.MAX_VALUE;
		for (double valid : VALID_ANGLES) {
			double diff = Math.abs(value - valid);
			if (diff < minDiff) {
				minDiff = diff;
				nearest = valid;
			}
		}
		return nearest;
	}

	/** 同类告警 15 秒内只弹一次；通知失败不能打断资源重载。 */
	private static void s1mtr$notify(EnumSet<RepairFlag> flags) {
		if (flags.isEmpty()) {
			return;
		}
		long now = System.currentTimeMillis();
		StringBuilder message = new StringBuilder("模型修复：");
		boolean any = false;
		for (RepairFlag flag : flags) {
			int index = flag.ordinal();
			if (now - LAST_WARN_MS[index] < WARN_COOLDOWN_MS) {
				continue;
			}
			LAST_WARN_MS[index] = now;
			if (any) {
				message.append("；");
			}
			message.append(flag.message);
			any = true;
		}
		if (!any) {
			return;
		}
		try {
			Notifications.show("§c[S1MTR] " + message, 6000, 0xFFFF5555);
		} catch (Throwable ignored) {
			// dev 环境不加载 Libbox、或库缺失时降级到日志，模型修复本身仍然生效。
			System.err.println("[S1MTR] " + message);
		}
	}
}
