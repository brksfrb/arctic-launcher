//#if MC >= 1.14
package com.arcticlauncher.mod.mixin;

import java.io.File;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.feature.FilePicker;
import com.arcticlauncher.client.feature.WorldImporter;
import com.arcticlauncher.client.notice.Notices;
import com.arcticlauncher.mod.Compat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Adds an "Import World" button (supporting both {@code .zip} archives and world
 * folders) and direct drag-and-drop world import to the in-game Select World screen.
 */
@Mixin(SelectWorldScreen.class)
abstract class SelectWorldScreenMixin extends Screen {
	@Shadow
	@Final
	protected Screen lastScreen;

	@Unique
	private Button arctic$importBtn;
	@Unique
	private Button arctic$importZipBtn;
	@Unique
	private Button arctic$importFolderBtn;
	@Unique
	private boolean arctic$importMenuOpen;

	private SelectWorldScreenMixin(Component title) {
		super(title);
	}

	@Inject(method = "init", at = @At("TAIL"))
	private void arctic$addImportButton(CallbackInfo ci) {
		this.arctic$importMenuOpen = false;
		int w = 96;
		int x = Math.max(4, this.width - w - 8);
		this.arctic$importBtn = arctic$makeButton(x, 8, w, 20, Lang.t("platform.import_world"), () -> {
			this.arctic$importMenuOpen = !this.arctic$importMenuOpen;
			arctic$syncImportMenu();
		});
		this.arctic$importZipBtn = arctic$makeButton(x, 32, w, 20, Lang.t("platform.import_world_zip"), () -> {
			this.arctic$importMenuOpen = false;
			arctic$syncImportMenu();
			FilePicker.pickFile(
					Lang.t("platform.choose_world_zip"),
					"World archive (*.zip)", // i18n-ignore
					null,
					new String[] { "zip" },
					file -> arctic$importPaths(Collections.singletonList(file.toPath())),
					() -> Notices.post(Lang.t("platform.import_world_failed"), Lang.t("platform.no_file_picker")));
		});
		this.arctic$importFolderBtn = arctic$makeButton(x, 56, w, 20, Lang.t("platform.import_world_folder"), () -> {
			this.arctic$importMenuOpen = false;
			arctic$syncImportMenu();
			FilePicker.pickFolder(
					Lang.t("platform.choose_world_folder"),
					null,
					dir -> arctic$importPaths(Collections.singletonList(dir.toPath())),
					() -> Notices.post(Lang.t("platform.import_world_failed"), Lang.t("platform.no_file_picker")));
		});
		arctic$syncImportMenu();
		//#if MC >= 1.17
		addRenderableWidget(this.arctic$importBtn);
		addRenderableWidget(this.arctic$importZipBtn);
		addRenderableWidget(this.arctic$importFolderBtn);
		//#else
		addButton(this.arctic$importBtn);
		addButton(this.arctic$importZipBtn);
		addButton(this.arctic$importFolderBtn);
		//#endif
	}

	//#if MC >= 1.19.4
	@Inject(method = "repositionElements", at = @At("TAIL"))
	private void arctic$repositionImportButtons(CallbackInfo ci) {
		int w = 96;
		int x = Math.max(4, this.width - w - 8);
		if (this.arctic$importBtn != null) {
			this.arctic$importBtn.setX(x);
			this.arctic$importBtn.setY(8);
		}
		if (this.arctic$importZipBtn != null) {
			this.arctic$importZipBtn.setX(x);
			this.arctic$importZipBtn.setY(32);
		}
		if (this.arctic$importFolderBtn != null) {
			this.arctic$importFolderBtn.setX(x);
			this.arctic$importFolderBtn.setY(56);
		}
	}
	//#endif

	//#if MC >= 1.16
	@Override
	public void onFilesDrop(List<Path> paths) {
		if (paths != null && !paths.isEmpty()) {
			java.util.List<Path> candidates = new java.util.ArrayList<>();
			for (Path path : paths) {
				if (WorldImporter.isCandidate(path)) {
					candidates.add(path);
				}
			}
			if (!candidates.isEmpty()) {
				arctic$importPaths(candidates);
				return;
			}
		}
		super.onFilesDrop(paths);
	}
	//#endif

	@Unique
	private void arctic$syncImportMenu() {
		if (this.arctic$importZipBtn != null) {
			Compat.visible(this.arctic$importZipBtn, this.arctic$importMenuOpen);
		}
		if (this.arctic$importFolderBtn != null) {
			Compat.visible(this.arctic$importFolderBtn, this.arctic$importMenuOpen);
		}
	}

	@Unique
	private void arctic$importPaths(List<Path> paths) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gameDirectory == null) {
			return;
		}
		Path saves = new File(mc.gameDirectory, "saves").toPath();
		final Screen back = this.lastScreen;
		WorldImporter.importAsync(paths, saves, res -> {
			if (!res.imported.isEmpty()) {
				String summary = res.imported.size() == 1
						? res.imported.get(0)
						: res.imported.size() + " worlds"; // i18n-ignore
				Notices.post(Lang.t("platform.world_imported"), summary);
				if (Compat.screen() instanceof SelectWorldScreen) {
					Compat.setScreen(new SelectWorldScreen(back));
				}
			} else if (res.error != null) {
				Notices.post(Lang.t("platform.import_world_failed"), res.error);
			}
		});
	}

	@Unique
	private static Button arctic$makeButton(int x, int y, int w, int h, String label, Runnable action) {
		//#if MC >= 1.19.3
		return Button.builder(Compat.literal(label), b -> action.run()).bounds(x, y, w, h).build();
		//#elif MC >= 1.16
		return new Button(x, y, w, h, Compat.literal(label), b -> action.run());
		//#else
		return new Button(x, y, w, h, label, b -> action.run());
		//#endif
	}
}
//#endif
