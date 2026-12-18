package top.s1metro.s1mtr;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import net.minecraft.client.gui.screen.Screen;
import top.s1metro.s1mtr.client.screen.S1mtrConfigScreen;

/** Mod Menu 入口：优先使用 Libbox 配置页，缺库时回退旧界面。 */
public class ModMenuIntegration implements ModMenuApi {

	@Override
	public ConfigScreenFactory getModConfigScreenFactory() {
		return this::createScreen;
	}

	private Screen createScreen(Screen parent) {
		// 只反射一个自有入口：本类常量池不出现 smile_libbox 类型，dev 缺库时不会解析失败。
		// 辅助类里做编译期强类型调用（Ui.config 的第二参数是 ConfigSpec，反射精确匹配会失败）。
		// 库缺失或 backend 未就绪时 Ui.config 返回 null，自然回退旧界面。
		try {
			final Class<?> helper = Class.forName("top.s1metro.s1mtr.client.S1mtrLibboxConfig");
			final Object screen = helper.getMethod("createScreen", Object.class)
					.invoke(null, parent);
			if (screen instanceof Screen mcScreen) {
				return mcScreen;
			}
			S1mtraddon.LOGGER.warn("[S1MTR] Libbox 配置页未就绪，回退旧界面");
		} catch (Throwable t) {
			// 反射只会包一层 InvocationTargetException，真正的原因（如旧库缺行级禁用 API）
			// 在 cause 里 —— 直接打出来，回退时一眼能看出是库版本问题还是别的问题。
			final Throwable cause = t.getCause() != null ? t.getCause() : t;
			S1mtraddon.LOGGER.warn("[S1MTR] Libbox 配置页不可用，回退旧界面: {}", cause.toString());
		}
		return new S1mtrConfigScreen(parent);
	}
}
