package com.arcticlauncher.mod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import org.junit.jupiter.api.Test;

class MenuKeyScreensTest {
	/** A screen with its own class hierarchy: a mod's GUI, a UI framework, a mod's chat. */
	abstract static class ModScreen extends Screen {
		ModScreen() { super(null); }
	}

	/** A mod's title screen replacement, built on the vanilla class. */
	abstract static class ModTitle extends TitleScreen {}

	/** TitleCompatTest's custom multiplayer screen: `new JoinMultiplayerScreen(new TitleScreen()) {}`. */
	abstract static class ModServers extends JoinMultiplayerScreen {
		ModServers() { super(null); }
	}

	@Test
	void vanillaNavigationTakesTheKeys() {
		assertTrue(MenuKeyScreens.takesKeys(TitleScreen.class, false));
		assertTrue(MenuKeyScreens.takesKeys(PauseScreen.class, false));
		assertTrue(MenuKeyScreens.takesKeys(JoinMultiplayerScreen.class, false));
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.advancements.AdvancementsScreen.class, false));
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.achievement.StatsScreen.class, false));
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.WinScreen.class, false));
	}

	@Test
	void deathAndDisconnectedScreensTakeTheKeys() {
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.DeathScreen.class, false));
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.DisconnectedScreen.class, false));
	}

	//#if MC >= 1.13 && MC < 1.16
	@Test
	void legacyResourcePackScreenTakesTheKeys() {
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.resourcepacks.ResourcePackSelectScreen.class, false));
	}
	//#endif

	//#if MC >= 1.21
	@Test
	void fontOptionsTakesTheKeys() {
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.options.FontOptionsScreen.class, false));
	}
	//#endif

	//#if MC >= 1.20.6 && MC < 1.21
	@Test
	void fontOptionsTakesTheKeysBeforeTheOptionsPackage() {
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.FontOptionsScreen.class, false));
	}
	//#endif

	//#if MC >= 26.3
	@Test
	void worldOptionsTakesTheKeys() {
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.WorldOptionsScreen.class, false));
	}
	//#endif

	//#if MC >= 26.1 && MC < 26.3
	@Test
	void worldOptionsTakesTheKeysInTheOptionsPackage() {
		assertTrue(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.options.WorldOptionsScreen.class, false));
	}
	//#endif

	@Test
	void subclassesOfNavigationScreensKeepVanillaNavigation() {
		assertTrue(MenuKeyScreens.takesKeys(ModTitle.class, false));
		assertTrue(MenuKeyScreens.takesKeys(ModServers.class, false));
	}

	@Test
	void otherScreensAreLeftAlone() {
		assertFalse(MenuKeyScreens.takesKeys(ModScreen.class, false));
		assertFalse(MenuKeyScreens.takesKeys(Screen.class, false));
		assertFalse(MenuKeyScreens.takesKeys(PageScreen.class, false));
	}

	@Test
	void textEntryAndVanillaEditorsAreLeftAlone() {
		assertFalse(MenuKeyScreens.takesKeys(TitleScreen.class, true));
		assertFalse(MenuKeyScreens.takesKeys(ChatScreen.class, false));
		assertFalse(MenuKeyScreens.takesKeys(BookEditScreen.class, false));
		assertFalse(MenuKeyScreens.takesKeys(CreateWorldScreen.class, false));
		assertFalse(MenuKeyScreens.takesKeys(SelectWorldScreen.class, false));
		assertFalse(MenuKeyScreens.takesKeys(AbstractContainerScreen.class, false));
		assertFalse(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.ConfirmScreen.class, false));
		assertFalse(MenuKeyScreens.takesKeys(net.minecraft.client.gui.screens.ProgressScreen.class, false));
	}
}
