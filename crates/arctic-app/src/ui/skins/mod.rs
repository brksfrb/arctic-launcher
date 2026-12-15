//! Cosmetics tab: your Arctic look (skin, cape and 3D cosmetics, seen by
//! every Arctic player, on any account), your Minecraft skin and capes
//! (Microsoft accounts), a 3D preview and a local library of skins.
//!
//! Clicking something wears it at once: the preview shows it right away
//! (`trying`) while the look is saved in the background; clicks made while
//! a save is still going are queued, and only the newest one is sent.

mod cape_gallery;
pub mod cape_maker;
mod cards;
mod decode;
mod gallery;
mod gpu;
pub(crate) use gpu::set_preview_depth;
mod model;
mod panels;
mod review;
mod sync;

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::time::{Duration, Instant};

use arctic_core::auth::Account;
use arctic_core::cosmetics::{CapeChoice, NewLook, Texture};
use arctic_core::skins::{self, Library, SkinEntry, Variant};
use eframe::egui::{self, ColorImage, TextureHandle, TextureOptions};

use crate::app::ArcticApp;
use crate::skin_tasks::{
    AccountSkin, ArcticState, CatalogState, CosmeticCatalog, SkinChange, merge_catalog,
};
use crate::tasks::Event;
use crate::toasts::Kind;
use crate::ui::arctic_access::{Access, LookOwner, PlayerSession, Request};
use crate::{t, tf};

/// The category picked in the rail on the right.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub enum Section {
    #[default]
    Skins,
    Capes,
    /// 3D cosmetics of one slot (`head`, `face`...).
    Slot(&'static str),
    Legacy,
}

impl Section {
    fn for_cosmetic(slot: &str, legacy: bool) -> Self {
        if legacy {
            Self::Legacy
        } else {
            Self::Slot(panels::slot_key(slot))
        }
    }
}

/// Something pointed at in a list, shown on the preview (not saved).
#[derive(Debug, Clone, PartialEq)]
pub enum Hover {
    Skin(String, Variant),
    /// Texture key; `None`: no cape.
    Cape(Option<String>),
    /// The cosmetics that would be worn after a click.
    Cosmetics(Vec<String>),
}

/// A change shown in the preview before the server has confirmed it.
/// `Some(None)` means "taken off".
#[derive(Debug, Clone, Default)]
pub struct Trying {
    /// Texture key and arm model.
    pub skin: Option<Option<(String, Variant)>>,
    /// Texture key.
    pub cape: Option<Option<String>>,
    pub cosmetics: Option<Vec<String>>,
    /// How cosmetics sit (by id).
    pub fit: Option<std::collections::BTreeMap<String, arctic_core::cosmetics::Fit>>,
}

/// Which skins the Skins section lists.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum SkinsView {
    #[default]
    Library,
    Gallery,
}

/// Which view the Capes section lists.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum CapesView {
    #[default]
    Collection,
    Gallery,
}

/// Texture hash encoded inside an `acape:<hash>` or `galcape:<hash>` key.
pub(super) fn cape_hash(key: &str) -> Option<&str> {
    key.strip_prefix("acape:")
        .or_else(|| key.strip_prefix("galcape:"))
}

/// A skin or cape uploaded to the GPU.
pub struct SkinTexture {
    pub handle: TextureHandle,
    /// Has the second layer on body and limbs (not a legacy 64×32 skin).
    pub overlay: bool,
    pub guessed: Variant,
    /// Animated capes: one texture per frame (`handle` is the first).
    frames: Vec<TextureHandle>,
    /// How long each frame shows (the cape's own speed).
    pub frame_secs: f64,
}

impl SkinTexture {
    /// The texture to draw at `time` (seconds): animated capes cycle.
    pub fn id_at(&self, time: f64) -> egui::TextureId {
        if self.frames.is_empty() || arctic_core::cosmetics::reduce_cape_motion() {
            return self.handle.id();
        }
        let frame = (time / self.frame_secs) as usize % self.frames.len();
        self.frames[frame].id()
    }

    /// Moves on screen (animated, and the viewer hasn't asked to freeze capes).
    pub fn animated(&self) -> bool {
        !self.frames.is_empty() && !arctic_core::cosmetics::reduce_cape_motion()
    }
}

/// A converted GIF cape shown before it is worn: the same frames and speed players will see.
struct CapePreview {
    png: Vec<u8>,
    /// Uploaded on first draw (needs the egui context).
    texture: Option<SkinTexture>,
    since: Instant,
}

/// Texture keys: `lib:<id>` library skin, `mc` Minecraft skin,
/// `mccape:<id>` Minecraft cape, `askin:<hash>` Arctic skin,
/// `acape:<hash>` Arctic cape, `acos:<hash>` Arctic cosmetic texture.
#[derive(Default)]
pub struct SkinsUi {
    loaded_for: Option<PathBuf>,
    pub library: Library,
    textures: HashMap<String, SkinTexture>,
    /// Keys whose PNG couldn't be read or decoded (not retried every frame).
    failed: HashSet<String>,
    /// Capes being decoded in the background.
    decoder: decode::Decoder,
    /// The cape card under the pointer: the only one animating.
    animating: Option<String>,
    /// When each texture was last asked for (unused ones are let go, see `forget_idle_images`).
    used: HashMap<String, std::time::Instant>,
    /// When a texture was last asked for by any card (the gallery's downloads go after a while).
    shown_at: Option<std::time::Instant>,
    pub section: Section,
    /// A GIF cape converted to its strip, playing in a dialog until it is worn or dropped.
    cape_preview: Option<CapePreview>,
    /// Library skin id -> the hash the server would store it under.
    lib_hashes: HashMap<String, String>,
    /// The frame this tab was last drawn in (to notice it being reopened).
    last_pass: Option<u64>,
    /// Account id → Minecraft skin state (Microsoft accounts).
    pub account: HashMap<String, Result<AccountSkin, String>>,
    pub busy: bool,
    skin_sync: sync::SkinSync,
    looks: HashMap<LookOwner, AccountLook>,
    from_game: HashMap<PlayerSession, Option<String>>,
    /// Public catalog shown before sign-in (or when account look loading fails).
    public_catalog: PublicCatalog,
    /// 3D assets are shared across accounts and the signed-out collection.
    cosmetic_catalog: CatalogState,
    catalog_finished_at: Option<Instant>,
    catalog_failures: usize,
    pub player_name: String,
    pub looking_up: bool,
    pub yaw: f32,
    pub pitch: f32,
    pub renaming: Option<(String, String)>,
    pub view: SkinsView,
    pub capes_view: CapesView,
    /// Capes you uploaded yourself (hashes, newest first): see arctic_core::skins::capes.
    pub own_capes: Vec<String>,
    /// OptiFine capes by account name (`None` = that name has none), and the names already asked.
    pub optifine: HashMap<String, Result<Option<Vec<u8>>, String>>,
    pub optifine_asked: HashSet<String>,
    /// Names looked up by hand (an OptiFine cape can sit under a name this launcher has no account for).
    pub optifine_manual: Vec<String>,
    /// The name being typed in the OptiFine lookup box.
    pub optifine_name: String,
    pub gallery: gallery::GalleryUi,
    pub cape_gallery: cape_gallery::CapeGalleryUi,
    pub cape_maker: Option<cape_maker::CapeMakerState>,
    /// Filters the list shown (skins, capes or cosmetics by name).
    pub search: String,
    /// Pointed at in the lists this frame (the preview shows it next frame).
    pub hover: Option<Hover>,
    /// Preview zoom (0 = not set yet: 1).
    pub zoom: f32,
    /// When the preview was last dragged (it turns by itself after a while).
    pub dragged_at: f64,
}

#[derive(Default)]
struct PublicCatalog {
    state: Option<Result<ArcticState, CapeCatalogError>>,
    request: Option<Request>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CapeCatalogError {
    TimedOut,
    Unavailable,
}

impl CapeCatalogError {
    fn message(self) -> &'static str {
        match self {
            Self::TimedOut => t!("accounts.request_timed_out"),
            Self::Unavailable => t!("skins.arctic_capes_are_unavailable"),
        }
    }
}

impl PublicCatalog {
    fn start(&mut self) -> Option<Request> {
        if self.request.is_some() {
            return None;
        }
        let request = Request::start();
        self.request = Some(request);
        Some(request)
    }

    fn finish(&mut self, request: Request) -> bool {
        if self.request != Some(request) {
            return false;
        }
        self.request = None;
        true
    }

    fn expire(&mut self, now: Instant) -> bool {
        if !self.request.is_some_and(|request| request.expired_at(now)) {
            return false;
        }
        self.request = None;
        self.fail(CapeCatalogError::TimedOut);
        true
    }

    fn fail(&mut self, error: CapeCatalogError) {
        if !self.state.as_ref().is_some_and(Result::is_ok) {
            self.state = Some(Err(error));
        }
    }
}

#[cfg(test)]
#[test]
fn a_stalled_cape_catalog_can_retry_before_the_old_worker_finishes() {
    let mut catalog = PublicCatalog::default();
    let request = catalog.start().unwrap();
    let deadline = request.deadline();
    assert!(!catalog.expire(deadline - Duration::from_millis(1)));
    assert!(catalog.expire(deadline));
    assert!(!catalog.expire(deadline));
    assert_eq!(
        catalog
            .state
            .as_ref()
            .and_then(|state| state.as_ref().err()),
        Some(&CapeCatalogError::TimedOut)
    );
    let retry = catalog.start().unwrap();
    assert!(!catalog.finish(request));
    assert!(catalog.finish(retry));
}

/// The cached look and pending changes for one player or a shared Arctic look.
#[derive(Default)]
struct AccountLook {
    state: Option<ArcticState>,
    loading: Option<Request>,
    load_error: Option<&'static str>,
    saving: Option<(Request, PlayerSession)>,
    save_error: Option<String>,
    trying: Trying,
    /// The newest look requested, including changes made while busy.
    intended: Option<NewLook>,
    queued_for: Option<PlayerSession>,
    saved_at: Option<f64>,
    gallery_selection: Option<uuid::Uuid>,
}

/// A delayed gallery pick is current only for the look it was made against.
struct GalleryWear<T> {
    id: uuid::Uuid,
    player: PlayerSession,
    owner: LookOwner,
    preview: T,
}

impl AccountLook {
    fn busy(&self) -> bool {
        self.loading.is_some() || self.saving.is_some()
    }

    fn next_save(&mut self) -> Option<(Request, NewLook, ArcticState)> {
        if self.busy() || self.queued_for.is_none() {
            return None;
        }
        let (next, state) = (self.intended.clone()?, self.state.clone()?);
        let request = Request::start();
        self.saving = Some((request, self.queued_for.take()?));
        self.save_error = None;
        Some((request, next, state))
    }

    fn edit(
        &mut self,
        player: &PlayerSession,
        edit: impl FnOnce(&mut NewLook),
        show: impl FnOnce(&mut Trying),
    ) {
        if let Some(state) = &self.state {
            self.gallery_selection = None;
            edit(self.intended.get_or_insert_with(|| state.current()));
            show(&mut self.trying);
            self.saved_at = None;
            self.queued_for = Some(player.clone());
        }
    }

    fn select_gallery<T>(
        &mut self,
        player: PlayerSession,
        owner: LookOwner,
        preview: T,
    ) -> GalleryWear<T> {
        let id = uuid::Uuid::new_v4();
        self.gallery_selection = Some(id);
        GalleryWear {
            id,
            player,
            owner,
            preview,
        }
    }
}

#[cfg(all(test, feature = "offline-accounts"))]
mod shared_look_tests {
    use super::*;
    use arctic_core::arctic_account::{AccountInfo, Identity};
    use arctic_core::auth::offline;
    use arctic_core::cosmetics::Look;

    #[test]
    fn a_new_selection_on_another_name_supersedes_delayed_skin_and_cape_picks() {
        let identities = [("one", "Pilot"), ("two", "CoPilot")]; // i18n-ignore
        let info = AccountInfo {
            identities: identities
                .map(|(id, name)| Identity {
                    id: id.into(),
                    name: name.into(),
                    kind: "name".into(),
                })
                .into(),
            shared_look: true,
            ..Default::default()
        };
        let [first, second] = identities
            .map(|(id, name)| PlayerSession::new(&offline::in_account(id, name).unwrap(), 1));
        let owner = first.look_owner(Some(&info), 0);
        let mut skins = SkinsUi::default();
        let look = skins.looks.entry(owner.clone()).or_default();
        look.state = Some(ArcticState {
            look: Look::default(),
            presets: Vec::new(),
            textures: Vec::new(),
        });
        let skin =
            look.select_gallery(first.clone(), owner.clone(), ("skin".into(), Variant::Slim));
        assert!(skins.has_gallery_selection(&skin));
        let skin_id = skin.id;
        skins.gallery.begin_wear(skin);

        let second_owner = second.look_owner(Some(&info), 0);
        assert!(skins.gallery.may_wear(&second_owner));
        assert!(!skins.gallery.may_wear(&second.look_owner(None, 0)));
        let look = skins.looks.get_mut(&second_owner).unwrap();
        let newer_skin = look.select_gallery(
            second.clone(),
            second_owner.clone(),
            ("newer-skin".into(), Variant::Slim),
        );
        assert_ne!(look.gallery_selection, Some(skin_id));
        skins.cancel_gallery_wear(&owner);
        assert!(skins.has_gallery_selection(&newer_skin));
        skins.gallery.begin_wear(newer_skin);
        assert_eq!(
            skins.gallery.preview(&owner).unwrap().0.as_str(),
            "newer-skin"
        );

        let cape = skins.looks.get_mut(&owner).unwrap().select_gallery(
            first.clone(),
            owner.clone(),
            "cape".into(),
        );
        let cape_id = cape.id;
        skins.cancel_gallery_wear(&owner);
        skins.cape_gallery.begin_wear(cape);
        assert!(skins.cape_gallery.may_wear(&second_owner));
        assert!(!skins.cape_gallery.may_wear(&first.look_owner(None, 0)));
        let look = skins.looks.get_mut(&second_owner).unwrap();
        let newer_cape = look.select_gallery(second, second_owner, "newer-cape".into());
        assert_ne!(look.gallery_selection, Some(cape_id));
        skins.cancel_gallery_wear(&owner);
        assert!(skins.has_gallery_selection(&newer_cape));
        skins.cape_gallery.begin_wear(newer_cape);
        assert_eq!(skins.cape_gallery.preview(&owner).unwrap(), "newer-cape");
    }

    #[test]
    fn changing_look_configuration_invalidates_picks_even_with_cached_account_info() {
        use crate::ui::arctic_access::look_configuration_changed;

        let mut info = AccountInfo {
            identities: [("one", "Pilot"), ("two", "CoPilot")] // i18n-ignore
                .map(|(id, name)| Identity {
                    id: id.into(),
                    name: name.into(),
                    kind: "name".into(),
                })
                .into(),
            ..Default::default()
        };
        let (tx, _) = std::sync::mpsc::channel();
        let mut tasks = crate::tasks::Tasks::new(
            tx,
            egui::Context::default(),
            arctic_core::storage::DataDirs::new(std::path::Path::new(".")),
        );
        let first = tasks.player_session(&offline::in_account("one", "Pilot").unwrap()); // i18n-ignore
        let second = tasks.player_session(&offline::in_account("two", "CoPilot").unwrap()); // i18n-ignore
        let owner = tasks.look_owner(&first, Some(&info));
        let pick = AccountLook::default().select_gallery(first.clone(), owner, "skin");
        let old_worker = tasks.clone();

        let mut shared = info.clone();
        shared.shared_look = true;
        assert!(look_configuration_changed(&info, &shared));
        tasks.look_generation.advance();
        // The server has enabled sharing from the second name. A delayed pick for
        // the first name must already be stale while the app still has the old info.
        assert!(tasks.is_current_player_session(&pick.player));
        assert!(tasks.look_owner(&pick.player, Some(&info)) != pick.owner);
        assert!(!old_worker.is_current_look_owner(&pick.owner));
        let shared_owner = tasks.look_owner(&second, Some(&shared));
        assert!(shared_owner == tasks.look_owner(&first, Some(&shared)));

        info = shared.clone();
        shared.identities.reverse();
        assert!(!look_configuration_changed(&info, &shared));
        shared.identities.pop();
        assert!(look_configuration_changed(&info, &shared));
        tasks.look_generation.advance();
        assert!(!tasks.is_current_look_owner(&shared_owner));
    }

    #[test]
    fn a_cape_edit_on_a_second_name_keeps_the_pending_shared_skin() {
        let identities = [("one", "Pilot"), ("two", "CoPilot")]; // i18n-ignore
        let mut info = AccountInfo {
            identities: identities
                .iter()
                .map(|(id, name)| Identity {
                    id: (*id).into(),
                    name: (*name).into(),
                    kind: "name".into(),
                })
                .collect(),
            shared_look: true,
            ..Default::default()
        };
        let [first, second] = identities
            .map(|(id, name)| PlayerSession::new(&offline::in_account(id, name).unwrap(), 1));
        let mut looks = HashMap::<LookOwner, AccountLook>::new();
        let look = looks.entry(first.look_owner(Some(&info), 0)).or_default();
        look.state = Some(ArcticState {
            look: Look {
                skin: Some("old-skin".into()),
                ..Default::default()
            },
            presets: Vec::new(),
            textures: Vec::new(),
        });
        let new_skin = Some((Texture::Png(vec![1, 2, 3]), Variant::Slim));
        look.edit(&first, |look| look.skin = new_skin.clone(), |_| ());
        assert_eq!(look.next_save().unwrap().1.skin, new_skin);
        let cape = Some(CapeChoice::Preset("new-cape".into()));

        let look = looks.entry(second.look_owner(Some(&info), 0)).or_default();
        look.edit(&second, |look| look.cape = cape.clone(), |_| ());
        assert!(look.next_save().is_none());
        look.saving = None;
        assert!(look.queued_for.as_ref() == Some(&second));
        let (_, next, _) = look.next_save().unwrap();
        assert_eq!(next.skin, new_skin);
        assert_eq!(next.cape, cape);

        info.shared_look = false;
        assert!(first.look_owner(Some(&info), 0) != second.look_owner(Some(&info), 0));
    }
}

impl SkinsUi {
    fn hover_skin(&mut self, key: &str, variant: Variant) {
        self.hover = Some(Hover::Skin(key.to_owned(), variant));
    }

    fn has_gallery_selection<T>(&self, wear: &GalleryWear<T>) -> bool {
        self.looks
            .get(&wear.owner)
            .is_some_and(|look| look.gallery_selection == Some(wear.id))
    }

    fn cancel_gallery_wear(&mut self, owner: &LookOwner) {
        self.gallery.cancel_wear(owner);
        self.cape_gallery.cancel_wear(owner);
    }
}

impl ArcticApp {
    fn skins_dir(&self) -> PathBuf {
        Library::dir(self.dirs.profile_root())
    }

    pub(super) fn own_capes_dir(&self) -> PathBuf {
        arctic_core::skins::capes::dir(self.dirs.profile_root())
    }

    /// Wear one of your own capes again (sent as its image, which the server keeps by hash).
    pub(super) fn wear_own_cape(&mut self, hash: &str) {
        match arctic_core::skins::capes::read(&self.own_capes_dir(), hash) {
            Ok(png) => self.set_arctic_cape(
                Some(CapeChoice::Custom(Texture::Png(png))),
                Some(format!("acape:{hash}")),
            ),
            Err(e) => self.toasts.push(
                Kind::Error,
                t!("skins.could_not_read_that_cape"),
                e.to_string(),
            ),
        }
    }

    /// Wear a cape image (kept with your other capes, to wear again later in one click).
    pub(super) fn wear_cape_image(&mut self, bytes: Vec<u8>) {
        let saved_hash = match arctic_core::skins::capes::save(&self.own_capes_dir(), &bytes) {
            Ok(hash) => {
                self.skins.own_capes.retain(|h| h != &hash);
                self.skins.own_capes.insert(0, hash.clone());
                Some(hash)
            }
            Err(e) => {
                log::warn!("keeping the cape: {e}");
                None
            }
        };
        if self.arctic_state().is_some() {
            // Shown by its hash once saved; until then the old cape stays.
            self.set_arctic_cape(Some(CapeChoice::Custom(Texture::Png(bytes))), None);
            if let Some(player) = self.active_player_session()
                && let Some(look) = self
                    .skins
                    .looks
                    .get_mut(&self.tasks.look_owner(&player, self.arctic.info.as_ref()))
            {
                look.trying.cape = None;
            }
        } else {
            if let Some(hash) = saved_hash {
                self.skins.hover = Some(Hover::Cape(Some(format!("acape:{hash}"))));
            }
            self.explain_obstacle();
        }
    }

    /// Take one of your own capes off the list (if it's worn, it stays worn).
    pub(super) fn forget_own_cape(&mut self, hash: &str) {
        match arctic_core::skins::capes::remove(&self.own_capes_dir(), hash) {
            Ok(()) => self.skins.own_capes.retain(|h| h != hash),
            Err(e) => self.toasts.push(
                Kind::Error,
                t!("skins.could_not_remove_that_cape"),
                e.to_string(),
            ),
        }
    }

    /// Load the library the first time the tab opens (per profile).
    fn ensure_skin_library(&mut self) {
        let dir = self.skins_dir();
        if self.skins.loaded_for.as_ref() == Some(&dir) {
            return;
        }
        // Debug builds: ARCTIC_DEVSHOT_YAW turns the preview (screenshots).
        let yaw = std::env::var("ARCTIC_DEVSHOT_YAW")
            .ok()
            .filter(|_| crate::devshot::enabled())
            .and_then(|v| v.parse().ok())
            .unwrap_or(0.5);
        let page = std::env::var("ARCTIC_DEVSHOT_PAGE")
            .ok()
            .filter(|_| crate::devshot::enabled());
        let view = if page.as_deref() == Some("gallery") {
            SkinsView::Gallery
        } else {
            SkinsView::Library
        };
        let capes_view = if matches!(page.as_deref(), Some("cape-gallery" | "capes-gallery")) {
            CapesView::Gallery
        } else {
            CapesView::Collection
        };
        // Debug builds: ARCTIC_DEVSHOT_SECTION picks the section (screenshots).
        let section = match std::env::var("ARCTIC_DEVSHOT_SECTION")
            .ok()
            .filter(|_| crate::devshot::enabled())
            .as_deref()
        {
            Some("capes") => Section::Capes,
            Some("cosmetics") => Section::Slot("head"),
            Some("face") => Section::Slot("face"),
            Some("back") => Section::Slot("back"),
            Some("shoulders") => Section::Slot("shoulders"),
            Some("arms") => Section::Slot("arms"),
            Some("body") => Section::Slot("body"),
            Some("legacy") => Section::Legacy,
            _ if capes_view == CapesView::Gallery => Section::Capes,
            _ => Section::default(),
        };
        self.skins = SkinsUi {
            view,
            capes_view,
            yaw,
            pitch: 0.12,
            section,
            ..SkinsUi::default()
        };
        // A set screenshot angle stays put (no turning by itself).
        if crate::devshot::enabled() && std::env::var_os("ARCTIC_DEVSHOT_YAW").is_some() {
            self.skins.dragged_at = -1.0;
        }
        self.skins.own_capes = arctic_core::skins::capes::list(&self.own_capes_dir());
        match Library::load(&dir) {
            Ok(mut lib) => {
                if let Err(e) = lib.dedupe(&dir) {
                    log::warn!("skin library cleanup: {e}");
                }
                self.skins.library = lib;
                // Nothing saved yet (every new player): start on the gallery, not an empty list.
                if self.skins.library.skins.is_empty() && !crate::devshot::enabled() {
                    self.skins.view = SkinsView::Gallery;
                }
            }
            Err(e) => self.toasts.push(
                Kind::Error,
                t!("skins.could_not_read_your_skin_library"),
                e.to_string(),
            ),
        }
        self.skins.loaded_for = Some(dir);
        self.probe_cape_gallery();
    }

    pub(crate) fn skins_tab(&mut self, ui: &mut egui::Ui) {
        self.ensure_skin_library();
        // Opened again: start from what you're wearing, not half-done edits.
        let pass = ui.ctx().cumulative_pass_nr();
        let opened = self.skins.last_pass.is_none_or(|last| pass > last + 1);
        if opened {
            self.skins.renaming = None;
        }
        self.skins.last_pass = Some(pass);
        if self.catalog_refresh_due(ui.ctx(), opened) {
            self.request_public_catalog();
        }
        self.request_skin_state(false);
        self.skins_page(ui);
        self.accept_dropped_skins(ui.ctx());
        self.cape_preview_dialog(ui.ctx());
    }

    /// A chosen GIF, converted, playing at the speed and with the frames players will see (and
    /// that the cape cards show) until you wear it or drop it.
    fn cape_preview_dialog(&mut self, ctx: &egui::Context) {
        let Some(preview) = self.skins.cape_preview.as_mut() else {
            return;
        };
        if preview.texture.is_none() {
            preview.texture = upload_cape(ctx, "cape-preview", &preview.png);
            if preview.texture.is_none() {
                self.skins.cape_preview = None;
                self.toasts.push(
                    Kind::Error,
                    t!("skins.could_not_read_file"),
                    t!("skins.gif_cape_preview_failed").to_owned(),
                );
                return;
            }
        }
        let texture = preview.texture.as_ref().expect("uploaded above");
        let id = texture.id_at(preview.since.elapsed().as_secs_f64());
        if texture.animated() {
            ctx.request_repaint_after(Duration::from_secs_f64(texture.frame_secs));
        }
        let (mut wear, mut cancel) = (false, false);
        egui::Modal::new(egui::Id::new("gif_cape_preview")).show(ctx, |ui| {
            ui.set_max_width(260.0);
            ui.heading(t!("skins.gif_cape_preview_title"));
            ui.add_space(8.0);
            ui.label(t!("skins.gif_cape_preview_note"));
            ui.add_space(8.0);
            // The back of the cape is 10×16 of the 64×32 layout (it scales with HD capes).
            let uv = egui::Rect::from_min_max(
                egui::pos2(1.0 / 64.0, 1.0 / 32.0),
                egui::pos2(11.0 / 64.0, 17.0 / 32.0),
            );
            ui.vertical_centered(|ui| {
                let (rect, _) =
                    ui.allocate_exact_size(egui::vec2(160.0, 256.0), egui::Sense::hover());
                ui.painter().image(id, rect, uv, egui::Color32::WHITE);
            });
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                wear = ui.button(t!("skins.use_this_cape")).clicked();
                cancel = ui.button(t!("skins.cancel")).clicked();
            });
        });
        if wear {
            if let Some(p) = self.skins.cape_preview.take() {
                self.wear_cape_image(p.png);
            }
        } else if cancel || ctx.input(|i| i.key_pressed(egui::Key::Escape)) {
            self.skins.cape_preview = None;
        }
    }

    fn catalog_refresh_due(&self, ctx: &egui::Context, opened: bool) -> bool {
        let Some(finished) = self.skins.catalog_finished_at else {
            return false;
        };
        if self.skin_state_busy() {
            return false;
        }
        if self.skins.cosmetic_catalog.error.is_some() {
            let delay = RETRY_CATALOG_AFTER[self.skins.catalog_failures - 1];
            let remaining = delay.saturating_sub(finished.elapsed());
            if opened || remaining.is_zero() {
                return true;
            }
            ctx.request_repaint_after(remaining);
            return false;
        }
        opened && finished.elapsed() >= CATALOG_MAX_AGE
    }

    fn active_look(&self) -> Option<&AccountLook> {
        self.skins.looks.get(&self.active_look_owner()?)
    }

    fn active_look_owner(&self) -> Option<LookOwner> {
        if self.arctic.look_mode_pending() {
            return None;
        }
        Some(
            self.tasks
                .look_owner(&self.active_player_session()?, self.arctic.info.as_ref()),
        )
    }

    pub(super) fn invalidate_account_looks(&mut self) {
        self.tasks.look_generation.advance();
        for owner in std::mem::take(&mut self.skins.looks).into_keys() {
            self.skins.cancel_gallery_wear(&owner);
        }
    }

    fn arctic_look_busy(&self) -> bool {
        self.active_look().is_some_and(AccountLook::busy)
    }

    fn skin_state_busy(&self) -> bool {
        self.arctic_look_busy() || self.skins.public_catalog.request.is_some()
    }

    fn request_arctic_look(&mut self, account: Account) {
        if self.arctic.look_mode_pending() {
            return;
        }
        let player = self.tasks.player_session(&account);
        let owner = self.tasks.look_owner(&player, self.arctic.info.as_ref());
        let look = self.skins.looks.entry(owner.clone()).or_default();
        if !look.busy() {
            let request = Request::start();
            look.loading = Some(request);
            self.tasks.arctic_look(account, player, owner, request);
        }
    }

    pub(crate) fn skin_access_tick(&mut self, ctx: &egui::Context) {
        if self.skins.public_catalog.expire(Instant::now()) {
            self.on_catalog_loaded(Err(CapeCatalogError::TimedOut.message().to_owned()));
            ctx.request_repaint();
        }
        let info = self.arctic.info.as_ref();
        self.skins.looks.retain(|owner, _| {
            self.tasks.is_current_look_owner(owner)
                && match owner {
                    LookOwner::Player(player, _) => self.tasks.look_owner(player, info) == *owner,
                    LookOwner::Shared(..) => info.is_some_and(|info| info.shared_look),
                }
        });
        let expired: Vec<_> = self
            .skins
            .looks
            .iter()
            .filter(|(_, look)| look.loading.is_some_and(Request::expired))
            .map(|(key, _)| key.clone())
            .collect();
        for key in expired {
            self.on_look_loaded(key, Err(t!("accounts.request_timed_out").to_owned()), true);
        }
        let expired_saves: Vec<_> = self
            .skins
            .looks
            .iter()
            .filter_map(|(owner, look)| {
                let (request, _) = look.saving.as_ref()?;
                request.expired().then(|| (owner.clone(), *request))
            })
            .collect();
        for (owner, request) in expired_saves {
            self.on_look_saved(
                owner,
                request,
                Err(t!("accounts.request_timed_out").to_owned()),
            );
        }
        if let Some(deadline) = self
            .skins
            .looks
            .values()
            .filter_map(|look| look.loading)
            .chain(
                self.skins
                    .looks
                    .values()
                    .filter_map(|look| look.saving.as_ref().map(|(request, _)| *request)),
            )
            .chain(self.skins.public_catalog.request)
            .map(Request::deadline)
            .min()
        {
            ctx.request_repaint_after(deadline.saturating_duration_since(Instant::now()));
        }
        self.skins
            .from_game
            .retain(|player, _| self.tasks.is_current_player_session(player));
        if !self.arctic.look_mode_pending()
            && let Some(player) = self.active_player_session()
            && self.skins.from_game.contains_key(&player)
        {
            if self.arctic_state().is_some() {
                if let Some(picked) = self.skins.from_game.remove(&player) {
                    self.wear_skin_from_game(picked);
                }
            } else if self.active_look().is_none()
                && let Some(account) = self.accounts.active().cloned()
            {
                self.request_arctic_look(account);
            }
        }
    }

    fn look_access(&self) -> Access {
        let look = self.active_look();
        Access::status(
            self.active_player_session().is_some(),
            self.arctic.look_mode_pending() || look.is_some_and(|look| look.loading.is_some()),
            look.is_some_and(|look| look.load_error.is_some()),
            look.is_some_and(|look| look.state.is_some()),
        )
    }

    fn trying_skin(&self) -> Option<Option<&(String, Variant)>> {
        let owner = self.active_look_owner()?;
        self.skins
            .gallery
            .preview(&owner)
            .map(Some)
            .or_else(|| self.active_look()?.trying.skin.as_ref().map(Option::as_ref))
    }

    fn trying_cape(&self) -> Option<Option<&String>> {
        let owner = self.active_look_owner()?;
        self.skins
            .cape_gallery
            .preview(&owner)
            .map(Some)
            .or_else(|| self.active_look()?.trying.cape.as_ref().map(Option::as_ref))
    }

    /// Whether the active account's own look is loaded (wearing needs it).
    pub(super) fn look_loaded(&self) -> bool {
        self.arctic_state().is_some()
    }

    /// What stops a click from wearing anything, if something does. The tab lists the whole
    /// collection before the account's look exists, so refused clicks must be explained.
    pub(super) fn wear_obstacle(&self) -> Option<WearObstacle> {
        (!self.look_loaded()).then(|| self.obstacle_reason())
    }

    fn obstacle_reason(&self) -> WearObstacle {
        match self.look_access() {
            Access::Guest => WearObstacle::final_answer(
                t!("skins.add_an_account_to_wear_this"),
                t!("skins.arctic_account_required"),
            ),
            Access::Failed => WearObstacle::worth_retrying(
                t!("skins.arctic_looks_are_unavailable_2"),
                t!("common.retry"),
            ),
            _ => WearObstacle::final_answer(
                t!("skins.loading_your_look"),
                t!("skins.one_moment_your_look_is_loading"),
            ),
        }
    }

    /// Toast the obstacle (error when a retry may help, info otherwise) and re-request the look
    /// in the retry case.
    pub(super) fn explain_obstacle(&mut self) {
        if let Some(WearObstacle {
            title,
            detail,
            retry,
        }) = self.wear_obstacle()
        {
            let kind = match retry {
                true => Kind::Error,
                false => Kind::Info,
            };
            self.toasts.push(kind, title, detail);
            if retry {
                self.request_skin_state(true);
            }
        }
    }

    pub(super) fn explain_obstacle_if(&mut self, turned_away: bool) {
        if turned_away {
            self.explain_obstacle();
        }
    }

    fn request_public_catalog(&mut self) {
        if let Some(request) = self.skins.public_catalog.start() {
            self.tasks.arctic_catalog(request);
        }
    }

    /// Fetch the active account's look and catalog, or the public collection when signed out.
    fn request_skin_state(&mut self, force: bool) {
        // A guest sees the public collection, like someone signed out.
        let Some(account) = self.accounts.active().filter(|a| a.on_arctic()).cloned() else {
            if (force || self.skins.public_catalog.state.is_none()) && !self.skin_state_busy() {
                self.request_public_catalog();
            }
            return;
        };
        let unknown = self
            .active_look()
            .is_none_or(|look| look.state.is_none() && look.load_error.is_none());
        if (force || unknown) && !self.arctic_look_busy() {
            self.request_arctic_look(account.clone());
        }
        if account.is_microsoft()
            && !self.skins.account.contains_key(&account.id)
            && !self.skins.busy
        {
            self.skins.busy = true;
            self.tasks.skin_account(account, SkinChange::None);
        }
    }

    fn change_minecraft_skin(&mut self, change: SkinChange) {
        let Some(account) = self.accounts.active().cloned() else {
            return;
        };
        if matches!(change, SkinChange::Upload(..) | SkinChange::Reset) {
            self.skins.skin_sync.cancel();
            self.skins.skin_sync.dismiss_notice();
        }
        self.skins.busy = true;
        self.tasks.skin_account(account, change);
    }

    pub(crate) fn arctic_state(&self) -> Option<&ArcticState> {
        self.active_look()?.state.as_ref()
    }

    /// Preset capes and their textures; wearing still needs `arctic_state`.
    pub(crate) fn catalog_state(&self) -> Option<&ArcticState> {
        self.arctic_state()
            .or_else(|| self.skins.public_catalog.state.as_ref()?.as_ref().ok())
    }

    fn cape_catalog_notice(&mut self, ui: &mut egui::Ui) {
        let catalog = &self.skins.public_catalog;
        if let Some(Err(error)) = catalog.state
            && catalog.request.is_none()
        {
            if self.arctic_access_notice(ui, Access::Failed, error.message()) {
                self.request_public_catalog();
            }
        } else {
            self.arctic_access_notice(ui, Access::Loading, t!("skins.arctic_capes_are_loading"));
        }
    }

    fn cosmetic_catalog(&self) -> Option<&CosmeticCatalog> {
        self.skins.cosmetic_catalog.catalog.as_ref()
    }

    /// Wear a change right away (`show` puts it in the preview) and save it:
    /// now, or after the save in progress (only the newest change is sent).
    fn change_look(&mut self, edit: impl FnOnce(&mut NewLook), show: impl FnOnce(&mut Trying)) {
        if let Some(key) = self.active_player_session() {
            self.change_account_look(&key, edit, show);
        }
    }

    fn change_account_look(
        &mut self,
        key: &PlayerSession,
        edit: impl FnOnce(&mut NewLook),
        show: impl FnOnce(&mut Trying),
    ) {
        if !self.tasks.is_current_player_session(key) {
            return;
        }
        let owner = self.tasks.look_owner(key, self.arctic.info.as_ref());
        let Some(look) = self.skins.looks.get_mut(&owner) else {
            return;
        };
        look.edit(key, edit, show);
        self.skins.cancel_gallery_wear(&owner);
        self.save_queued_look(&owner);
    }

    fn select_gallery_wear<T>(&mut self, preview: T) -> Option<GalleryWear<T>> {
        let player = self.active_player_session()?;
        let owner = self.tasks.look_owner(&player, self.arctic.info.as_ref());
        let look = self.skins.looks.get_mut(&owner)?;
        look.state.as_ref()?;
        let wear = look.select_gallery(player, owner, preview);
        self.skins.cancel_gallery_wear(&wear.owner);
        Some(wear)
    }

    fn gallery_wear_is_current<T>(&self, wear: &GalleryWear<T>) -> bool {
        self.tasks.is_current_player_session(&wear.player)
            && self
                .tasks
                .look_owner(&wear.player, self.arctic.info.as_ref())
                == wear.owner
            && self.skins.has_gallery_selection(wear)
            && self.accounts.accounts.iter().any(|account| {
                account.on_arctic() && self.tasks.player_session(account) == wear.player
            })
    }

    fn save_queued_look(&mut self, owner: &LookOwner) -> bool {
        if let Some(look) = self.skins.looks.get_mut(owner)
            && let Some(player) = look.queued_for.clone()
            && let Some(account) =
                self.accounts.accounts.iter().find(|account| {
                    account.on_arctic() && self.tasks.player_session(account) == player
                })
            && let Some((request, next, state)) = look.next_save()
        {
            self.tasks
                .save_arctic_look(account.clone(), owner.clone(), request, next, state);
            return true;
        }
        false
    }

    fn retry_look_save(&mut self) {
        let Some(player) = self.active_player_session() else {
            return;
        };
        let Some(owner) = self.active_look_owner() else {
            return;
        };
        let Some(look) = self.skins.looks.get_mut(&owner) else {
            return;
        };
        if look.trying.skin.is_some()
            && let Some((Texture::Png(png), variant)) =
                look.intended.as_ref().and_then(|l| l.skin.as_ref())
            && let Some(account) = sync::sync_account(&self.settings, self.accounts.active())
        {
            self.skins
                .skin_sync
                .equip(&account.id, png, *variant, Instant::now());
        }
        look.queued_for = Some(player);
        self.save_queued_look(&owner);
    }

    fn wear_skin(&mut self, entry: &SkinEntry) {
        match Library::read_png(&self.skins_dir(), &entry.id) {
            Ok(png) => {
                let variant = entry.variant;
                let key = format!("lib:{}", entry.id);
                self.wear_skin_png(key, png, variant);
            }
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("skins.could_not_read_skin"), e.to_string()),
        }
    }

    fn wear_skin_png(&mut self, key: String, png: Vec<u8>, variant: Variant) {
        if let Some(owner) = self.active_player_session() {
            self.wear_account_skin(&owner, key, png, variant);
        }
    }

    fn wear_account_skin(
        &mut self,
        owner: &PlayerSession,
        key: String,
        png: Vec<u8>,
        variant: Variant,
    ) {
        if !self.tasks.is_current_player_session(owner)
            || self
                .skins
                .looks
                .get(&self.tasks.look_owner(owner, self.arctic.info.as_ref()))
                .is_none_or(|look| look.state.is_none())
        {
            return;
        }
        if self.active_player_session().as_ref() == Some(owner)
            && let Some(account) = sync::sync_account(&self.settings, self.accounts.active())
        {
            self.skins
                .skin_sync
                .equip(&account.id, &png, variant, Instant::now());
        }
        self.change_account_look(
            owner,
            |l| l.skin = Some((Texture::Png(png), variant)),
            |t| t.skin = Some(Some((key, variant))),
        );
    }

    /// The game's skin picker chose a library skin (`None`: the Minecraft skin).
    pub(crate) fn wear_skin_from_game(&mut self, id: Option<String>) {
        let Some(player) = self.active_player_session() else {
            return;
        };
        self.ensure_skin_library();
        if self.arctic_state().is_none() {
            self.skins.from_game.insert(player, id);
            if let Some(account) = self.accounts.active().cloned() {
                self.request_arctic_look(account);
            }
            return;
        }
        self.skins.from_game.remove(&player);
        let Some(id) = id else {
            self.stop_wearing_skin();
            return;
        };
        let entry = self
            .skins
            .library
            .skins
            .iter()
            .find(|s| s.id == id)
            .cloned();
        match entry {
            Some(entry) => self.wear_skin(&entry),
            None => log::warn!("the game picked skin {id}, which isn't in the library"),
        }
    }

    /// The game's "Add skin": into the library under its name (or found there already), then worn,
    /// the same as adding and clicking it here.
    pub(crate) fn add_skin_from_game(&mut self, name: &str, png: &[u8], slim: Option<bool>) {
        self.ensure_skin_library();
        let variant = slim.map(|slim| {
            if slim {
                Variant::Slim
            } else {
                Variant::Classic
            }
        });
        if let Some(entry) = self.add_skin(name, png, variant) {
            self.wear_skin_from_game(Some(entry.id));
        }
    }

    /// Back to the Minecraft skin (for Arctic players too).
    fn stop_wearing_skin(&mut self) {
        if let Some(owner) = self.active_player_session() {
            self.skins.skin_sync.cancel();
            self.change_account_look(&owner, |l| l.skin = None, |t| t.skin = Some(None));
        }
    }

    /// `key`: the cape's texture key for the preview (`None`: no cape).
    pub(super) fn set_arctic_cape(&mut self, cape: Option<CapeChoice>, key: Option<String>) {
        if let Some(owner) = self.active_player_session() {
            self.set_account_cape(&owner, cape, key);
        }
    }

    fn set_account_cape(
        &mut self,
        owner: &PlayerSession,
        cape: Option<CapeChoice>,
        key: Option<String>,
    ) {
        let cosmetics = cape.is_some().then(|| {
            let mut ids = self
                .skins
                .looks
                .get(&self.tasks.look_owner(owner, self.arctic.info.as_ref()))
                .and_then(|look| {
                    look.trying
                        .cosmetics
                        .as_ref()
                        .or_else(|| Some(&look.state.as_ref()?.look.cosmetics))
                })
                .cloned()
                .unwrap_or_default();
            self.without_cape_cosmetics(&mut ids);
            ids
        });
        let shown = cosmetics.clone();
        self.change_account_look(
            owner,
            |l| {
                l.cape = cape;
                if let Some(ids) = cosmetics {
                    l.cosmetics = Some(ids);
                }
            },
            |t| {
                t.cape = Some(key);
                if shown.is_some() {
                    t.cosmetics = shown;
                }
            },
        );
    }

    fn without_cape_cosmetics(&self, ids: &mut Vec<String>) {
        if let Some(state) = self.cosmetic_catalog() {
            ids.retain(|id| {
                !state
                    .items
                    .iter()
                    .any(|asset| asset.item.id == *id && asset.item.slot == "cape")
            });
        }
    }

    /// Turn "Animate" on or off for one cape (remembered per cape); if it is
    /// the cape being worn, publish the matching image at once.
    fn set_cape_animate(&mut self, preset: &arctic_core::cosmetics::Preset, on: bool) {
        let wearing = self.worn_animated_cape().is_some_and(|w| w.id == preset.id);
        self.settings.capes_still.retain(|id| id != &preset.id);
        if !on {
            self.settings.capes_still.push(preset.id.clone());
        }
        self.persist_settings();
        if wearing {
            let shown = match (&preset.still, on) {
                (Some(still), false) => still.clone(),
                _ => preset.texture.clone(),
            };
            self.change_look(
                |look| look.cape = Some(preset.choice(on)),
                |trying| trying.cape = Some(Some(format!("acape:{shown}"))),
            );
        }
    }

    /// How worn cosmetics sit, including a change still being saved.
    pub(super) fn current_fits(
        &self,
    ) -> std::collections::BTreeMap<String, arctic_core::cosmetics::Fit> {
        // Debug builds: ARCTIC_DEVSHOT_FIT=id:up,forward,mirror;... (screenshots).
        if crate::devshot::enabled()
            && let Ok(spec) = std::env::var("ARCTIC_DEVSHOT_FIT")
        {
            return spec
                .split(';')
                .filter_map(|one| {
                    let (id, v) = one.split_once(':')?;
                    let n: Vec<i8> = v.split(',').filter_map(|x| x.parse().ok()).collect();
                    let fit = arctic_core::cosmetics::Fit {
                        up: *n.first()?,
                        forward: *n.get(1)?,
                        mirror: n.get(2) == Some(&1),
                    };
                    Some((id.to_owned(), fit))
                })
                .collect();
        }
        match (
            self.active_look().and_then(|look| look.trying.fit.as_ref()),
            self.arctic_state(),
        ) {
            (Some(fit), _) => fit.clone(),
            (None, Some(state)) => state.look.fit.clone(),
            (None, None) => Default::default(),
        }
    }

    /// Wear `id` like this (the default fit forgets it).
    pub(super) fn set_fit(&mut self, id: &str, fit: arctic_core::cosmetics::Fit) {
        let mut all = self.current_fits();
        if fit.is_default() {
            all.remove(id);
        } else {
            all.insert(id.to_owned(), fit);
        }
        let shown = all.clone();
        self.change_look(|l| l.fit = Some(all), |t| t.fit = Some(shown));
    }

    fn set_cosmetics(&mut self, ids: Vec<String>) {
        let shown = ids.clone();
        self.change_look(|l| l.cosmetics = Some(ids), |t| t.cosmetics = Some(shown));
    }

    /// The server's hash for a library skin (worked out once).
    fn library_hash(&mut self, id: &str) -> Option<String> {
        if !self.skins.lib_hashes.contains_key(id) {
            let png = Library::read_png(&self.skins_dir(), id).ok()?;
            self.skins
                .lib_hashes
                .insert(id.to_owned(), arctic_core::cosmetics::texture_hash(&png));
        }
        self.skins.lib_hashes.get(id).cloned()
    }

    /// Texture for a key (see `SkinsUi`), uploading on first use. A cape key ending in
    /// [`STILL`] is its first frame only.
    pub(crate) fn skin_texture(&mut self, ctx: &egui::Context, key: &str) -> Option<&SkinTexture> {
        self.skins.shown_at = Some(std::time::Instant::now());
        match self.skins.used.get_mut(key) {
            Some(at) => *at = std::time::Instant::now(),
            None => {
                self.skins
                    .used
                    .insert(key.to_owned(), std::time::Instant::now());
            }
        }
        if key == MANNEQUIN && !self.skins.textures.contains_key(key) {
            self.skins.textures.insert(key.to_owned(), mannequin(ctx));
        }
        if key == WHITE && !self.skins.textures.contains_key(key) {
            self.skins.textures.insert(key.to_owned(), white(ctx));
        }
        if !self.skins.textures.contains_key(key) {
            if self.skins.failed.contains(key) {
                return None;
            }
            self.take_decoded(ctx);
            if self.skins.textures.contains_key(key) {
                return self.skins.textures.get(key);
            }
            if self.skins.decoder.is_pending(key) {
                return None;
            }
            let png = self.skin_png(full_key(key))?;
            // Capes can be huge stacks of frames: decoded in the background.
            if is_cape(key) {
                self.skins
                    .decoder
                    .request(ctx, key, png, cape_width(key), key.ends_with(STILL));
                return None;
            }
            let Some(mut texture) = upload(ctx, key, &png) else {
                self.skins.failed.insert(key.to_owned());
                return None;
            };
            if let Some(secs) = self.cape_frame_secs(key) {
                texture.frame_secs = secs;
            }
            self.skins.textures.insert(key.to_owned(), texture);
        }
        self.skins.textures.get(key)
    }

    /// Upload the capes the background decoder has finished.
    fn take_decoded(&mut self, ctx: &egui::Context) {
        for done in self.skins.decoder.finished(ctx) {
            let Some(frames) = done.frames else {
                self.skins.failed.insert(done.key);
                continue;
            };
            let Some(mut texture) = cape_texture(ctx, &done.key, frames) else {
                self.skins.failed.insert(done.key);
                continue;
            };
            if let Some(secs) = self.cape_frame_secs(&done.key) {
                texture.frame_secs = secs;
            }
            self.skins.textures.insert(done.key, texture);
        }
    }

    /// Let go of textures not drawn for a while: the Cosmetics tab's skins and capes after leaving
    /// it, or ones scrolled away; the gallery's downloads once the tab has been left. They are
    /// decoded (or fetched) again when they come back.
    pub(crate) fn forget_idle_images(&mut self) {
        let now = std::time::Instant::now();
        for key in crate::trim::stale_keys(&self.skins.used, now, UNUSED_TEXTURE) {
            self.skins.used.remove(&key);
            self.skins.textures.remove(&key);
        }
        if self.tab != crate::app::Tab::Skins
            && crate::trim::is_idle(self.skins.shown_at, now, UNUSED_GALLERY)
        {
            if !self.skins.gallery.pngs.is_empty() {
                self.skins.gallery.release();
            }
            if !self.skins.cape_gallery.pngs.is_empty() {
                self.skins.cape_gallery.release();
            }
        }
        self.chat.release_pictures(now, UNUSED_TEXTURE);
    }

    /// The window is going out of sight: every texture and download that can be rebuilt goes.
    pub(crate) fn trim_now(&mut self, ctx: &egui::Context) {
        self.skins.textures.clear();
        self.skins.used.clear();
        self.skins.gallery.release();
        self.skins.cape_gallery.release();
        self.chat.release_pictures_now();
        crate::trim::now(ctx);
    }

    /// The playback speed a preset cape asks for (`acape:` keys; others play at the default).
    fn cape_frame_secs(&self, key: &str) -> Option<f64> {
        let hash = full_key(key).strip_prefix("acape:")?;
        let presets = &self.catalog_state()?.presets;
        presets
            .iter()
            .find(|p| p.is_texture(hash))
            .map(arctic_core::cosmetics::Preset::frame_secs)
    }

    fn skin_png(&self, key: &str) -> Option<Vec<u8>> {
        // A texture embedded in a mesh cosmetic: `amesh:<mesh hash>:<image number>`.
        if let Some(rest) = key.strip_prefix("amesh:") {
            let (hash, number) = rest.split_once(':')?;
            let (_, mesh) = self
                .cosmetic_catalog()?
                .meshes
                .iter()
                .find(|(item, _)| item.mesh == hash)?;
            return mesh.images.get(number.parse::<usize>().ok()?).cloned();
        }
        if let Some(id) = key.strip_prefix("lib:") {
            return Library::read_png(&self.skins_dir(), id).ok();
        }
        if let Some(hash) = key.strip_prefix("gal:") {
            return self.skins.gallery.pngs.get(hash).cloned();
        }
        if let Some(hash) = key.strip_prefix("galcape:") {
            return self.skins.cape_gallery.pngs.get(hash).cloned();
        }
        if let Some(name) = key.strip_prefix("ofcape:") {
            return self
                .skins
                .optifine
                .get(name)
                .and_then(|r| r.as_ref().ok())
                .and_then(|png| png.clone());
        }
        if let Some(hash) = key.strip_prefix("acos:") {
            return self
                .cosmetic_catalog()?
                .textures
                .iter()
                .find_map(|(h, png)| (h == hash).then(|| png.clone()));
        }
        if let Some(hash) = key
            .strip_prefix("askin:")
            .or_else(|| key.strip_prefix("acape:"))
        {
            if let Some(png) = self.catalog_state().and_then(|s| s.png(hash)) {
                return Some(png.to_vec());
            }
            if key.starts_with("acape:") {
                if let Ok(png) = arctic_core::skins::capes::read(&self.own_capes_dir(), hash) {
                    return Some(png);
                }
                // A cape worn from the gallery: its download, while it is still held.
                return self.skins.cape_gallery.pngs.get(hash).cloned();
            }
            return None;
        }
        let account = self.accounts.active()?;
        let state = self.skins.account.get(&account.id)?.as_ref().ok()?;
        match key.strip_prefix("mccape:") {
            Some(cape) => state
                .capes
                .iter()
                .find(|(id, _)| id == cape)
                .map(|(_, png)| png.clone()),
            None if key == "mc" => state.skin_png.clone(),
            None => None,
        }
    }

    /// Add a skin to the library (or find it there); its entry.
    fn add_skin(&mut self, name: &str, png: &[u8], variant: Option<Variant>) -> Option<SkinEntry> {
        let dir = self.skins_dir();
        if let Some(existing) = self.skins.library.find_same(&dir, png) {
            let existing = existing.clone();
            self.toasts.push(
                Kind::Info,
                t!("skins.already_in_your_library"),
                existing.name.clone(),
            );
            return Some(existing);
        }
        match self.skins.library.add(&dir, name, png, variant) {
            Ok(entry) => {
                self.toasts
                    .push(Kind::Success, tf!("skins.added", name = entry.name), "");
                Some(entry)
            }
            Err(e) => {
                self.toasts
                    .push(Kind::Error, t!("skins.could_not_add_skin"), e.to_string());
                None
            }
        }
    }

    fn remove_skin(&mut self, id: &str) {
        let dir = self.skins_dir();
        if let Err(e) = self.skins.library.remove(&dir, id) {
            self.toasts.push(
                Kind::Error,
                t!("skins.could_not_delete_skin"),
                e.to_string(),
            );
        }
        self.skins.textures.remove(&format!("lib:{id}"));
        self.skins.lib_hashes.remove(id);
    }

    fn update_skin(&mut self, id: &str, change: impl FnOnce(&mut SkinEntry)) {
        let dir = self.skins_dir();
        if let Err(e) = self.skins.library.update(&dir, id, change) {
            self.toasts
                .push(Kind::Error, t!("skins.could_not_save_skin"), e.to_string());
        }
    }

    fn set_minecraft_skin(&mut self, entry: &SkinEntry) {
        match Library::read_png(&self.skins_dir(), &entry.id) {
            Ok(png) => self.change_minecraft_skin(SkinChange::Upload(entry.variant, png)),
            Err(e) => self
                .toasts
                .push(Kind::Error, t!("skins.could_not_read_skin"), e.to_string()),
        }
    }

    /// PNG files dropped onto the window while the tab is open.
    fn accept_dropped_skins(&mut self, ctx: &egui::Context) {
        let dropped = ctx.input(|i| i.raw.dropped_files.clone());
        for file in dropped {
            let bytes = match file.bytes() {
                Ok(b) => b,
                Err(e) => {
                    self.toasts
                        .push(Kind::Error, t!("skins.could_not_read_file"), e);
                    continue;
                }
            };
            let name = crate::skin_tasks::file_stem(file.path());
            let _ = self.add_skin(&name, &bytes, None);
        }
    }

    /// An offline account's avatar is the face of the skin it wears (Microsoft accounts get theirs
    /// from Mojang).
    fn update_offline_face(&mut self, owner: &PlayerSession, state: &ArcticState) {
        let Some(account) =
            self.accounts.accounts.iter().find(|a| {
                !a.is_microsoft() && a.on_arctic() && self.tasks.player_session(a) == *owner
            })
        else {
            return;
        };
        let Some(png) = state.look.skin.as_deref().and_then(|h| state.png(h)) else {
            return;
        };
        match arctic_core::auth::avatar::face_from_skin(png) {
            Ok(face) => {
                arctic_core::auth::avatar::store_face(&self.dirs, &account.uuid, &face);
                self.faces.insert(account.uuid.clone(), face);
            }
            Err(e) => log::debug!("avatar from the worn skin: {e}"),
        }
    }

    fn on_look_loaded(
        &mut self,
        owner: LookOwner,
        result: Result<ArcticState, String>,
        timed_out: bool,
    ) {
        let Some(look) = self.skins.looks.get_mut(&owner) else {
            return;
        };
        look.loading = None;
        match result {
            Ok(state) => {
                look.load_error = None;
                self.skins.failed.clear();
                look.state = Some(state);
            }
            Err(_) => {
                look.load_error = Some(if timed_out {
                    t!("accounts.request_timed_out")
                } else if look.state.is_some() {
                    t!("skins.couldnt_refresh_your_look")
                } else {
                    t!("skins.arctic_looks_are_unavailable_2")
                });
                if look.state.is_none() {
                    self.request_public_catalog();
                }
            }
        }
        self.save_queued_look(&owner);
    }

    fn on_look_saved(
        &mut self,
        owner: LookOwner,
        request: Request,
        result: Result<ArcticState, String>,
    ) {
        if !self.tasks.is_current_look_owner(&owner) {
            return;
        }
        let Some(look) = self.skins.looks.get_mut(&owner) else {
            return;
        };
        let Some((_, player)) = look.saving.take_if(|(saving, _)| *saving == request) else {
            return;
        };
        look.save_error = result.as_ref().err().cloned();
        let state = match result {
            Ok(state) => {
                self.skins.failed.clear();
                self.skins.skin_sync.saved(&player.account_id, &state.look);
                self.update_offline_face(&player, &state);
                Some(state)
            }
            Err(e) => {
                self.toasts
                    .push(Kind::Error, t!("skins.couldnt_save_your_look"), e);
                None
            }
        };
        let saved = state.is_some();
        if saved && let Some(look) = self.skins.looks.get_mut(&owner) {
            look.state = state;
        }
        let queued = self.save_queued_look(&owner);
        if !saved {
            self.skins.skin_sync.save_failed(&player.account_id, queued);
        }
        if saved
            && !queued
            && let Some(look) = self.skins.looks.get_mut(&owner)
        {
            look.intended = None;
            look.queued_for = None;
            look.trying = Trying::default();
            look.saved_at = Some(now_secs_f64());
        }
    }

    fn on_catalog_loaded(&mut self, result: Result<CosmeticCatalog, String>) {
        self.skins.catalog_finished_at = Some(Instant::now());
        self.skins.catalog_failures = if result.is_ok() {
            0
        } else {
            (self.skins.catalog_failures + 1).min(RETRY_CATALOG_AFTER.len())
        };
        self.skins.cosmetic_catalog =
            merge_catalog(self.skins.cosmetic_catalog.catalog.take(), result);
        self.skins.failed.clear();
    }

    pub(crate) fn on_skins_event(&mut self, event: Event) {
        match event {
            Event::SkinAccount(account_id, result) => {
                self.skins.busy = false;
                self.skins.textures.retain(|k, _| !k.starts_with("mc"));
                self.skins.failed.clear();
                if let Err(e) = &result {
                    self.toasts.push(
                        Kind::Error,
                        t!("skins.minecraft_skin_change_failed"),
                        e.clone(),
                    );
                }
                self.skins.account.insert(account_id, result);
            }
            Event::ArcticLook(player, owner, request, result) => {
                if !self.tasks.is_current_look_owner(&owner)
                    || self.skins.looks.get(&owner).and_then(|look| look.loading) != Some(request)
                    || request.expired()
                {
                    return;
                }
                let result = result.map(|loaded| {
                    self.on_catalog_loaded(loaded.catalog);
                    self.update_offline_face(&player, &loaded.look);
                    loaded.look
                });
                self.on_look_loaded(owner, result, false);
            }
            Event::MinecraftSkinSynced(root, account_id, result) => {
                self.on_minecraft_skin_synced(root, account_id, result);
            }
            Event::ArcticLookSaved(owner, request, result) => {
                self.on_look_saved(owner, request, result);
            }
            Event::ArcticCatalog(request, result) => {
                if self.skins.public_catalog.request != Some(request) {
                    return;
                }
                if self.skins.public_catalog.expire(Instant::now()) {
                    self.on_catalog_loaded(Err(CapeCatalogError::TimedOut.message().to_owned()));
                }
                if self.skins.public_catalog.finish(request) {
                    match result {
                        Ok(loaded) => {
                            self.on_catalog_loaded(loaded.catalog);
                            self.skins.public_catalog.state = Some(Ok(loaded.look));
                        }
                        Err(_) => {
                            log::warn!("public looks catalog failed");
                            let error = CapeCatalogError::Unavailable;
                            self.on_catalog_loaded(Err(error.message().to_owned()));
                            self.skins.public_catalog.fail(error);
                        }
                    }
                }
            }
            Event::PlayerSkin(name, result) => {
                self.skins.looking_up = false;
                match result {
                    Ok((png, variant)) => {
                        let _ = self.add_skin(&name, &png, Some(variant));
                        self.skins.player_name.clear();
                    }
                    Err(e) => self
                        .toasts
                        .push(Kind::Error, t!("skins.could_not_get_skin"), e),
                }
            }
            Event::SkinPngSaved(result) | Event::CapePngSaved(result) => match result {
                Ok(Some(())) => self.toasts.push(Kind::Success, t!("skins.png_saved"), ""),
                Ok(None) => {}
                Err(e) => self
                    .toasts
                    .push(Kind::Error, t!("skins.png_save_failed"), e),
            },
            Event::SkinFile(result) => match result {
                Ok(Some((name, bytes))) => {
                    let _ = self.add_skin(&name, &bytes, None);
                }
                Ok(None) => {}
                Err(e) => self
                    .toasts
                    .push(Kind::Error, t!("skins.could_not_read_file"), e),
            },
            e @ (Event::Gallery(..)
            | Event::GalleryTaken(..)
            | Event::GalleryDone(..)
            | Event::GalleryShared(..)
            | Event::GalleryReview(..)) => self.on_gallery_event(e),
            e @ (Event::CapeGallery(..)
            | Event::CapeGalleryTextures(..)
            | Event::CapeGalleryTaken(..)
            | Event::CapeGalleryReported(..)
            | Event::CapeGalleryShared(..)
            | Event::CapeGalleryReview(..)) => self.on_cape_gallery_event(e),
            e @ (Event::CapeMakerFile(..) | Event::CapeMakerBuilt(..)) => {
                self.on_cape_maker_event(e)
            }
            Event::CapeFile(result) => match result {
                Ok(Some(bytes)) => self.wear_cape_image(bytes),
                Ok(None) => {}
                Err(e) => self
                    .toasts
                    .push(Kind::Error, t!("skins.could_not_read_file"), e),
            },
            Event::CapeGif(result) => match result {
                Ok(Some(png)) => {
                    self.skins.cape_preview = Some(CapePreview {
                        png,
                        texture: None,
                        since: Instant::now(),
                    });
                }
                Ok(None) => {}
                Err(e) => self
                    .toasts
                    .push(Kind::Error, t!("skins.could_not_read_file"), e),
            },
            Event::OptifineCape(name, result) => {
                if let Err(e) = &result {
                    log::info!("OptiFine cape of {name}: {e}");
                }
                if self.skins.optifine_manual.contains(&name) {
                    match &result {
                        Ok(None) => self.toasts.push(
                            Kind::Info,
                            t!("skins.no_optifine_cape"),
                            tf!("skins.optifine_has_no_cape_for", name = name),
                        ),
                        Err(e) => self.toasts.push(
                            Kind::Error,
                            t!("skins.could_not_reach_optifines_cape_server"),
                            e.clone(),
                        ),
                        Ok(Some(_)) => {}
                    }
                }
                self.skins.optifine.insert(name, result);
            }
            _ => {}
        }
    }
}

fn upload(ctx: &egui::Context, key: &str, png: &[u8]) -> Option<SkinTexture> {
    // Capes are 64×32 (or larger multiples, or stacked animation frames);
    // skins go through the skin decoder.
    if key.starts_with("mccape:") || key.starts_with("acape:") || key.starts_with("galcape:") {
        return upload_cape(ctx, key, png);
    }
    if key.starts_with("acos:") {
        return upload_plain(ctx, key, png);
    }
    if key.starts_with("amesh:") {
        return upload_mesh_texture(ctx, key, png);
    }
    let image = skins::decode(png).ok()?;
    let color = ColorImage::from_rgba_unmultiplied([64, 64], &image.rgba);
    let handle = ctx.load_texture(key, color, TextureOptions::NEAREST);
    Some(SkinTexture {
        handle,
        overlay: !image.legacy,
        guessed: image.guess_variant(),
        frames: Vec::new(),
        frame_secs: arctic_core::cosmetics::CAPE_FRAME_SECS,
    })
}

/// Texture key of a single white texel (for meshes painted with vertex colors alone).
pub(crate) const WHITE: &str = "white";

fn white(ctx: &egui::Context) -> SkinTexture {
    let color = ColorImage::from_rgba_unmultiplied([2, 2], &[255; 16]);
    SkinTexture {
        handle: ctx.load_texture(WHITE, color, TextureOptions::NEAREST),
        overlay: false,
        guessed: Variant::Classic,
        frames: Vec::new(),
        frame_secs: arctic_core::cosmetics::CAPE_FRAME_SECS,
    }
}

/// A texture embedded in a mesh cosmetic (any size up to 1024 on a side; the
/// mesh file's own check already looked at the header).
fn upload_mesh_texture(ctx: &egui::Context, key: &str, png: &[u8]) -> Option<SkinTexture> {
    let (w, h) = arctic_core::cosmetics::png_size(png)?;
    let max = arctic_core::cosmetic_models::mesh::MAX_TEXTURE_SIDE;
    if w == 0 || h == 0 || w > max || h > max {
        return None;
    }
    let image = image::load_from_memory(png).ok()?.to_rgba8();
    let size = [image.width() as usize, image.height() as usize];
    let color = ColorImage::from_rgba_unmultiplied(size, image.as_raw());
    Some(SkinTexture {
        handle: ctx.load_texture(key, color, TextureOptions::NEAREST),
        overlay: false,
        guessed: Variant::Classic,
        frames: Vec::new(),
        frame_secs: arctic_core::cosmetics::CAPE_FRAME_SECS,
    })
}

/// Texture key of the display model shown when there's no skin yet.
pub(crate) const MANNEQUIN: &str = "mannequin";

/// A small, original Minecraft-style skin for trying on cosmetics before a
/// player skin is selected. Only the standard 64×64 base UV islands are drawn.
fn mannequin(ctx: &egui::Context) -> SkinTexture {
    let mut rgba = vec![0u8; 64 * 64 * 4];
    let mut paint = |x0: usize, y0: usize, w: usize, h: usize, color: [u8; 4]| {
        for y in y0..y0 + h {
            for x in x0..x0 + w {
                let i = (y * 64 + x) * 4;
                rgba[i..i + 4].copy_from_slice(&color);
            }
        }
    };
    const HAIR: [u8; 4] = [37, 34, 53, 255];
    const HAIR_LIGHT: [u8; 4] = [72, 65, 92, 255];
    const SKIN: [u8; 4] = [226, 169, 129, 255];
    const SKIN_SIDE: [u8; 4] = [198, 133, 104, 255];
    const EYE: [u8; 4] = [29, 39, 55, 255];
    const JACKET: [u8; 4] = [39, 87, 139, 255];
    const JACKET_SIDE: [u8; 4] = [31, 66, 111, 255];
    const JACKET_BACK: [u8; 4] = [35, 76, 124, 255];
    const TRIM: [u8; 4] = [82, 211, 215, 255];
    const SHIRT: [u8; 4] = [235, 227, 205, 255];
    const PANTS: [u8; 4] = [42, 54, 78, 255];
    const PANTS_SIDE: [u8; 4] = [33, 43, 64, 255];
    const BOOTS: [u8; 4] = [24, 35, 52, 255];

    // Head: a readable, deliberately simple face, with shaded sides and a
    // short blocky fringe. The back stays quiet beneath capes and headpieces.
    paint(8, 0, 8, 8, HAIR);
    paint(16, 0, 8, 8, HAIR);
    paint(0, 8, 8, 8, SKIN_SIDE);
    paint(8, 8, 8, 8, SKIN);
    paint(16, 8, 8, 8, SKIN_SIDE);
    paint(24, 8, 8, 8, HAIR);
    paint(0, 8, 8, 3, HAIR);
    paint(16, 8, 8, 3, HAIR);
    paint(8, 8, 8, 2, HAIR);
    paint(8, 10, 2, 1, HAIR);
    paint(14, 10, 2, 1, HAIR);
    paint(10, 11, 1, 2, EYE);
    paint(13, 11, 1, 2, EYE);
    paint(11, 14, 2, 1, SKIN_SIDE);
    paint(9, 1, 5, 1, HAIR_LIGHT);
    paint(25, 9, 5, 1, HAIR_LIGHT);

    // Jacket: clear cyan shoulder line and cuffs, restrained back detail so
    // the cape or cosmetic remains the focus of the try-on.
    paint(20, 16, 8, 4, JACKET);
    paint(28, 16, 8, 4, JACKET_SIDE);
    paint(16, 20, 4, 12, JACKET_SIDE);
    paint(20, 20, 8, 12, JACKET);
    paint(28, 20, 4, 12, JACKET_SIDE);
    paint(32, 20, 8, 12, JACKET_BACK);
    paint(20, 20, 8, 1, TRIM);
    paint(32, 20, 8, 1, TRIM);
    paint(23, 21, 2, 9, SHIRT);
    paint(23, 22, 2, 1, TRIM);
    paint(20, 30, 8, 2, JACKET_SIDE);
    paint(33, 23, 1, 5, TRIM);
    paint(38, 23, 1, 5, TRIM);

    // Both classic-width arms use the same colors but their own UV islands.
    for (x, y) in [(40, 16), (32, 48)] {
        paint(x + 4, y, 4, 4, JACKET);
        paint(x + 8, y, 4, 4, JACKET_SIDE);
        paint(x, y + 4, 4, 12, JACKET_SIDE);
        paint(x + 4, y + 4, 4, 12, JACKET);
        paint(x + 8, y + 4, 4, 12, JACKET_SIDE);
        paint(x + 12, y + 4, 4, 12, JACKET_BACK);
        paint(x + 4, y + 4, 4, 1, TRIM);
        paint(x + 4, y + 12, 4, 1, TRIM);
        paint(x, y + 13, 16, 3, SKIN_SIDE);
        paint(x + 4, y + 13, 4, 3, SKIN);
    }

    // Trouser legs and boots are dark enough to keep bright cosmetics legible.
    for (x, y) in [(0, 16), (16, 48)] {
        paint(x + 4, y, 4, 4, PANTS);
        paint(x + 8, y, 4, 4, PANTS_SIDE);
        paint(x, y + 4, 4, 12, PANTS_SIDE);
        paint(x + 4, y + 4, 4, 12, PANTS);
        paint(x + 8, y + 4, 4, 12, PANTS_SIDE);
        paint(x + 12, y + 4, 4, 12, PANTS_SIDE);
        paint(x, y + 13, 16, 3, BOOTS);
        paint(x + 5, y + 6, 1, 6, JACKET_SIDE);
    }
    let color = ColorImage::from_rgba_unmultiplied([64, 64], &rgba);
    SkinTexture {
        handle: ctx.load_texture(MANNEQUIN, color, TextureOptions::NEAREST),
        overlay: false,
        guessed: Variant::Classic,
        frames: Vec::new(),
        frame_secs: arctic_core::cosmetics::CAPE_FRAME_SECS,
    }
}

/// Largest cosmetic texture side (as the server and game allow).
const MAX_COSMETIC_TEXTURE: u32 = 512;

/// A cosmetic texture: any power-of-two PNG up to 512 on a side.
fn upload_plain(ctx: &egui::Context, key: &str, png: &[u8]) -> Option<SkinTexture> {
    let (w, h) = arctic_core::cosmetics::png_size(png)?;
    let side = |s: u32| (1..=MAX_COSMETIC_TEXTURE).contains(&s) && s.is_power_of_two();
    if !side(w) || !side(h) {
        return None;
    }
    let image = image::load_from_memory(png).ok()?.to_rgba8();
    let size = [image.width() as usize, image.height() as usize];
    let color = ColorImage::from_rgba_unmultiplied(size, image.as_raw());
    let handle = ctx.load_texture(key, color, TextureOptions::NEAREST);
    Some(SkinTexture {
        handle,
        overlay: false,
        guessed: Variant::Classic,
        frames: Vec::new(),
        frame_secs: arctic_core::cosmetics::CAPE_FRAME_SECS,
    })
}

/// A cape texture; animated capes become one texture per frame.
fn upload_cape(ctx: &egui::Context, key: &str, png: &[u8]) -> Option<SkinTexture> {
    cape_texture(ctx, key, decode::cape_frames(png, CAPE_WIDTH)?)
}

/// Appended to a cape key for its first frame alone: cards stand still until hovered.
pub(super) const STILL: &str = "@still";
/// Appended to a cape key for the big 3D preview: the cape at its native resolution.
pub(super) const HD: &str = "@hd";
/// Cards keep capes at most this wide: a card shows the back ~110 px tall, and each frame is a
/// quarter of a 1024-wide one's 2 MB. The 3D preview (`HD` keys) is never scaled down: it
/// draws the cape several times larger than a card.
const CAPE_WIDTH: u32 = 512;

/// The widest a cape under `key` is kept: native for the preview, `CAPE_WIDTH` for cards.
fn cape_width(key: &str) -> u32 {
    if key.ends_with(HD) {
        arctic_core::cosmetics::MAX_CAPE_WIDTH
    } else {
        CAPE_WIDTH
    }
}
/// A cape texture not drawn for this long is let go.
const UNUSED_TEXTURE: std::time::Duration = std::time::Duration::from_secs(20);
/// The gallery's downloaded skins are let go this long after the last card showed one.
const UNUSED_GALLERY: std::time::Duration = std::time::Duration::from_secs(60);
/// Why nothing can be worn: a toast title, its detail, and whether trying again may help.
pub(super) struct WearObstacle {
    title: &'static str,
    detail: String,
    retry: bool,
}

impl WearObstacle {
    fn final_answer(title: &'static str, detail: &str) -> Self {
        Self {
            title,
            detail: detail.to_owned(),
            retry: false,
        }
    }

    fn worth_retrying(title: &'static str, detail: impl Into<String>) -> Self {
        Self {
            title,
            detail: detail.into(),
            retry: true,
        }
    }
}

/// Records whether wearing is currently allowed and whether any click got turned away.
pub(super) struct WearGate {
    allowed: bool,
    refused: bool,
}

impl WearGate {
    pub(super) fn new(allowed: bool) -> Self {
        Self {
            allowed,
            refused: false,
        }
    }

    /// Call on a click that wants to wear: true if it may, else it is noted as refused.
    pub(super) fn permit(&mut self) -> bool {
        self.refused |= !self.allowed;
        self.allowed
    }

    /// Like [`Self::permit`], but a refusal while `busy` is silent.
    pub(super) fn permit_unless_busy(&mut self, busy: bool) -> bool {
        self.refused |= !self.allowed && !busy;
        self.allowed
    }

    /// Fold in a refusal found elsewhere.
    pub(super) fn merge(&mut self, refused: bool) {
        self.refused |= refused;
    }

    pub(super) fn turned_away(&self) -> bool {
        self.refused
    }
}
const CATALOG_MAX_AGE: Duration = Duration::from_secs(5 * 60);
const RETRY_CATALOG_AFTER: [Duration; 3] = [
    Duration::from_secs(5),
    Duration::from_secs(15),
    Duration::from_secs(60),
];

fn is_cape(key: &str) -> bool {
    key.starts_with("mccape:")
        || key.starts_with("acape:")
        || key.starts_with("ofcape:")
        || key.starts_with("galcape:")
}

/// The key without the still-frame or HD suffix.
fn full_key(key: &str) -> &str {
    let key = key.strip_suffix(STILL).unwrap_or(key);
    key.strip_suffix(HD).unwrap_or(key)
}

/// Decoded cape frames as textures (one per frame).
fn cape_texture(ctx: &egui::Context, key: &str, frames: Vec<ColorImage>) -> Option<SkinTexture> {
    let count = frames.len();
    let frames: Vec<TextureHandle> = frames
        .into_iter()
        .enumerate()
        .map(|(i, color)| ctx.load_texture(format!("{key}#{i}"), color, TextureOptions::NEAREST))
        .collect();
    let handle = frames.first()?.clone();
    Some(SkinTexture {
        handle,
        overlay: false,
        guessed: Variant::Classic,
        frames: if count > 1 { frames } else { Vec::new() },
        frame_secs: arctic_core::cosmetics::CAPE_FRAME_SECS,
    })
}

/// Seconds since the Unix epoch, for "saved just now" notes.
fn now_secs_f64() -> f64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0.0, |d| d.as_secs_f64())
}
