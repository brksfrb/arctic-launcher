package com.arcticlauncher.mod;

//#if MC >= 1.21
import net.minecraft.client.gui.screens.options.AccessibilityOptionsScreen;
import net.minecraft.client.gui.screens.options.ChatOptionsScreen;
import net.minecraft.client.gui.screens.options.LanguageSelectScreen;
import net.minecraft.client.gui.screens.options.MouseSettingsScreen;
import net.minecraft.client.gui.screens.options.OnlineOptionsScreen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.client.gui.screens.options.SkinCustomizationScreen;
import net.minecraft.client.gui.screens.options.SoundOptionsScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.gui.screens.options.controls.ControlsScreen;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.client.gui.screens.options.FontOptionsScreen;
//#else
//#if MC >= 1.14
import net.minecraft.client.gui.screens.AccessibilityOptionsScreen;
//#endif
import net.minecraft.client.gui.screens.ChatOptionsScreen;
import net.minecraft.client.gui.screens.LanguageSelectScreen;
//#if MC >= 1.14
import net.minecraft.client.gui.screens.MouseSettingsScreen;
//#endif
//#if MC >= 1.18
import net.minecraft.client.gui.screens.OnlineOptionsScreen;
//#endif
import net.minecraft.client.gui.screens.OptionsScreen;
import net.minecraft.client.gui.screens.SkinCustomizationScreen;
//#if MC >= 1.14
import net.minecraft.client.gui.screens.SoundOptionsScreen;
//#endif
import net.minecraft.client.gui.screens.VideoSettingsScreen;
import net.minecraft.client.gui.screens.controls.ControlsScreen;
import net.minecraft.client.gui.screens.controls.KeyBindsScreen;
//#if MC >= 1.20.6
import net.minecraft.client.gui.screens.FontOptionsScreen;
//#endif
//#endif
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.PauseScreen;
//#if MC < 26.2
import net.minecraft.client.gui.screens.ShareToLanScreen;
//#endif
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.WinScreen;
//#if MC >= 1.19.4
import net.minecraft.client.gui.screens.CreditsAndAttributionScreen;
//#endif
import net.minecraft.client.gui.screens.achievement.StatsScreen;
import net.minecraft.client.gui.screens.advancements.AdvancementsScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
//#if MC >= 1.16
import net.minecraft.client.gui.screens.packs.PackSelectionScreen;
import net.minecraft.client.gui.screens.social.SocialInteractionsScreen;
//#endif
//#if MC >= 1.13 && MC < 1.16
import net.minecraft.client.gui.screens.resourcepacks.ResourcePackSelectScreen;
//#endif
//#if MC >= 26.3
import net.minecraft.client.gui.screens.WorldOptionsScreen;
//#else
//#if MC >= 26.1
import net.minecraft.client.gui.screens.options.WorldOptionsScreen;
//#endif
//#endif
//#if MC >= 1.19.3
import net.minecraft.client.gui.screens.telemetry.TelemetryInfoScreen;
//#endif

/**
 * Where Arctic takes the menu key (Right Shift) and the search key (Ctrl+K) over an open screen.
 * Only Minecraft's own navigation screens qualify: a listed class or a subclass of one (a mod's
 * title or pause screen keeps vanilla's navigation). Any other screen (a mod's own screen, a UI
 * framework, a mod's chat) is left alone, because the key could be going to a text field that
 * does not consume a bare Shift press. This is an allowlist of classes, not a package or jar
 * check, so it holds under Yarn, intermediary and Mojang names alike.
 */
public final class MenuKeyScreens {
	private MenuKeyScreens() {}

	private static final Class<?>[] NAVIGATION = {
			TitleScreen.class, PauseScreen.class, JoinMultiplayerScreen.class,
			OptionsScreen.class, VideoSettingsScreen.class, ControlsScreen.class,
			LanguageSelectScreen.class, SkinCustomizationScreen.class, ChatOptionsScreen.class,
			//#if MC >= 1.14
			SoundOptionsScreen.class, AccessibilityOptionsScreen.class, MouseSettingsScreen.class,
			//#endif
			//#if MC >= 1.18
			OnlineOptionsScreen.class,
			//#endif
			//#if MC < 26.2
			ShareToLanScreen.class,
			//#endif
			//#if MC >= 1.16
			PackSelectionScreen.class, SocialInteractionsScreen.class,
			//#endif
			//#if MC >= 1.19.3
			TelemetryInfoScreen.class,
			//#endif
			//#if MC >= 1.19.4
			CreditsAndAttributionScreen.class,
			//#endif
			//#if MC >= 1.20.6
			FontOptionsScreen.class,
			//#endif
			//#if MC >= 1.13 && MC < 1.16
			ResourcePackSelectScreen.class,
			//#endif
			//#if MC >= 26.1
			WorldOptionsScreen.class,
			//#endif
			StatsScreen.class, AdvancementsScreen.class, WinScreen.class,
			DeathScreen.class, DisconnectedScreen.class,
	};

	/** A listed vanilla navigation screen, or a subclass of one. */
	public static boolean navigation(Class<?> screen) {
		for (Class<?> vanilla : NAVIGATION) {
			if (vanilla.isAssignableFrom(screen)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Arctic takes the keys over this screen: a navigation screen that is not an Arctic page,
	 * an inventory, the key binding list, or one with text entry focus ({@code typing}).
	 */
	public static boolean takesKeys(Class<?> screen, boolean typing) {
		return !typing && navigation(screen)
				&& !PageScreen.class.isAssignableFrom(screen)
				&& !AbstractContainerScreen.class.isAssignableFrom(screen)
				&& !KeyBindsScreen.class.isAssignableFrom(screen);
	}
}
