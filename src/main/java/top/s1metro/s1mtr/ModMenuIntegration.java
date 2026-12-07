package top.s1metro.s1mtr;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import net.minecraft.client.gui.screen.Screen;
import top.s1metro.s1mtr.client.screen.S1mtrConfigScreen;

public class ModMenuIntegration implements ModMenuApi {

	@Override
	public ConfigScreenFactory getModConfigScreenFactory() {
		return parent -> new S1mtrConfigScreen(parent);
	}
}
