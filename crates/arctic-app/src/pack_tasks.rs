//! Background jobs for resource packs and shaders.

use std::path::PathBuf;

use arctic_core::instances::Instance;
use arctic_core::mods::pack_info::{self, PackInfo};
use arctic_core::mods::pack_updates::{self, PackUpdate};
use arctic_core::mods::packs::{self, PackKind};
use arctic_core::mods::{self, SearchQuery};
use arctic_core::{Error, Progress, ProgressInfo, Result};

use crate::tasks::{Event, ProgressSnapshot, Tasks};
use crate::{t, tf};
/// A finished pack install.
#[derive(Debug, Clone)]
pub struct PackDone {
    pub file: String,
    /// What else happened ("Iris added so shaders work").
    pub note: String,
    /// The Vanilla instance's shader switch was turned on.
    pub shaders_switched_on: bool,
}

/// Which Modrinth projects the listed packs are (for their preview cards).
#[derive(Debug, Clone)]
pub struct PackInfoDone {
    pub game_dir: PathBuf,
    pub kind: PackKind,
    /// The packs asked about: file name and size.
    pub requested: Vec<(String, u64)>,
    pub result: std::result::Result<Vec<PackInfo>, String>,
    /// A resource pack's own `pack.png`, by file name.
    pub local_icons: Vec<(String, Vec<u8>)>,
}

impl Tasks {
    /// Find the Modrinth project of each pack (names, icons) and read the packs' own icons.
    pub fn pack_info(&self, game_dir: PathBuf, kind: PackKind, requested: Vec<(String, u64)>) {
        self.run(move |t| {
            let names: Vec<String> = requested.iter().map(|(name, _)| name.clone()).collect();
            let result = pack_info::identify(kind, &game_dir, &names).map_err(|e| e.to_string());
            let known: std::collections::HashSet<&str> = result
                .iter()
                .flatten()
                .map(|info| info.file_name.as_str())
                .collect();
            let local_icons = if kind == PackKind::Resource {
                names
                    .iter()
                    .filter(|name| !known.contains(name.as_str()))
                    .filter_map(|name| {
                        Some((name.clone(), pack_info::local_icon(&game_dir, kind, name)?))
                    })
                    .collect()
            } else {
                Vec::new()
            };
            t.send(Event::PackInfo(PackInfoDone {
                game_dir,
                kind,
                requested,
                result,
                local_icons,
            }));
        });
    }

    /// "Look for updates" for an instance's resource packs or shaders.
    pub fn pack_updates_check(&self, instance: Instance, kind: PackKind, game: String) {
        self.run(move |t| {
            let result = pack_updates::check(kind, &instance.game_dir(t.dirs()), &game)
                .map_err(|e| e.to_string());
            t.send(Event::PackUpdatesChecked(instance.id, kind, result));
        });
    }

    /// Install the newer files (each replacing its old one, keeping it switched on or off).
    pub fn pack_updates_apply(
        &self,
        instance: Instance,
        kind: PackKind,
        game: String,
        updates: Vec<PackUpdate>,
    ) {
        self.run(move |t| {
            let _guard = t.content_lock();
            let progress = |p: ProgressInfo| t.send(Event::ModProgress(ProgressSnapshot::from(p)));
            let result = pack_updates::apply(
                kind,
                &instance.game_dir(t.dirs()),
                &game,
                &updates,
                &progress,
            )
            .map_err(|e| e.to_string());
            t.send(Event::PackUpdatesApplied(instance.id, kind, result));
        });
    }

    pub fn pack_search(&self, request: u64, query: SearchQuery) {
        self.run(move |t| {
            let result = mods::search(&query).map_err(|e| e.to_string());
            t.send(Event::PackSearch(request, result));
        });
    }

    /// Install a pack and switch it on; shaders bring Iris (Oculus on Forge).
    pub fn pack_install(&self, instance: Instance, kind: PackKind, project: String, game: String) {
        self.pack_install_selected(instance, kind, project, game, None);
    }

    pub fn pack_install_version(
        &self,
        instance: Instance,
        kind: PackKind,
        project: String,
        game: String,
        version_id: String,
        allow_other_game: bool,
    ) {
        let chosen = Some((version_id, allow_other_game));
        self.pack_install_selected(instance, kind, project, game, chosen);
    }

    fn pack_install_selected(
        &self,
        instance: Instance,
        kind: PackKind,
        project: String,
        game: String,
        chosen: Option<(String, bool)>,
    ) {
        self.run(move |t| {
            let _guard = t.content_lock();
            let chosen = chosen.as_ref().map(|(id, allow)| (id.as_str(), *allow));
            let result = t
                .pack_install_blocking(&instance, kind, &project, &game, chosen, None)
                .map_err(crate::tasks::content_install_error);
            t.send(Event::PackInstalled(instance.id.clone(), project, result));
        });
    }

    pub(crate) fn pack_install_blocking(
        &self,
        instance: &Instance,
        kind: PackKind,
        project: &str,
        game: &str,
        chosen: Option<(&str, bool)>,
        discover_progress: Option<Progress>,
    ) -> Result<PackDone> {
        let pack_progress =
            |p: ProgressInfo| self.send(Event::ModProgress(ProgressSnapshot::from(p)));
        let progress = discover_progress.unwrap_or(&pack_progress);
        let game_dir = instance.game_dir(self.dirs());
        // A chosen version is checked before Iris is added for it.
        let selected = match chosen {
            Some((id, allow_other_game)) => {
                progress(ProgressInfo::stage(t!("tasks.finding_a_version")));
                Some(packs::selected_version(kind, id, game, allow_other_game)?)
            }
            None => None,
        };
        let mut note = String::new();
        let mut shaders_switched_on = false;
        // No Iris build for this Minecraft version (1.8.9): the pack is only stored, and nothing
        // is added or switched on for it.
        let shaders_possible = game.is_empty() || mods::iris_auto::iris_available(game);
        if kind == PackKind::Shader && !shaders_possible {
            note = t!("tasks.shaders_arent_available_on_this_version_so_the").into();
        } else if kind == PackKind::Shader {
            match instance.loader.kind() {
                // Plain Vanilla has no shader support: the pack is only stored.
                None if instance.is_plain_vanilla() => {}
                // The Arctic instance gets Iris through its shader switch.
                None => {
                    shaders_switched_on = !instance.shaders;
                    if shaders_switched_on {
                        note = t!("tasks.shaders_are_on_for_this_instance_iris_comes").into();
                    }
                }
                Some(loader) => {
                    let index = mods::index_path(&self.dirs().instance_dir(&instance.id));
                    let shader_mod = packs::shader_mod(loader);
                    let have = mods::list(&game_dir.join("mods"), &index)?.iter().any(|m| {
                        m.tracked
                            .as_ref()
                            .is_some_and(|t| t.project_id == shader_mod)
                    });
                    if !have {
                        mods::install(
                            shader_mod,
                            game,
                            loader,
                            &game_dir.join("mods"),
                            &index,
                            progress,
                        )
                        .map_err(|e| {
                            Error::Other(tf!(
                                "tasks.shaders_need_iris_which_couldnt_be_installed",
                                e = e
                            ))
                        })?;
                        note = t!("tasks.iris_was_added_so_shaders_work").into();
                    }
                }
            }
        }
        let installed = match &selected {
            Some(selected) if discover_progress.is_some() => {
                let mut present = std::collections::HashSet::new();
                if kind == PackKind::Shader {
                    // Iris-format packs use the shader loader prepared above.
                    let shader_mod = instance
                        .loader
                        .kind()
                        .map_or(packs::IRIS, packs::shader_mod);
                    present.insert(shader_mod.to_owned());
                    present.insert(packs::IRIS.to_owned());
                }
                packs::install_with_dependencies(selected, game, &game_dir, &present, progress)?
            }
            Some(selected) => packs::install_selected(selected, &game_dir, progress)?,
            None => packs::install(kind, project, game, &game_dir, progress)?,
        };
        if let Err(e) = installed.activate(&game_dir, game) {
            note = tf!("tasks.installed_but_not_switched_on", e = e);
        }
        if installed.used_fallback {
            if !note.is_empty() {
                note.push(' ');
            }
            note.push_str(if selected.is_some() {
                t!("tasks.chosen_file_is_tagged_for_another")
            } else {
                t!("tasks.installed_the_newest_file_tagged_for_another")
            });
        }
        Ok(PackDone {
            file: installed.file_name,
            note,
            shaders_switched_on,
        })
    }
}
