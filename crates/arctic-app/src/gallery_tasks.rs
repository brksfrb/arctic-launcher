//! Background jobs for the skin gallery.

use arctic_core::auth::Account;
use arctic_core::cosmetics::{
    self, CapeGalleryItem, CapeGalleryPage, CapeShareSource, GalleryItem, GalleryPage, GallerySort,
};
use arctic_core::skins::Variant;

use crate::skin_tasks::{cached, in_parallel};
use crate::t;
use crate::tasks::{Event, Tasks};
/// A gallery page with every skin's texture.
#[derive(Debug, Clone, Default)]
pub struct GalleryResult {
    /// Where this page starts (0: a fresh search).
    pub offset: usize,
    pub page: GalleryPage,
    /// (texture hash, PNG)
    pub textures: Vec<(String, Vec<u8>)>,
}

/// A cape gallery page (textures are fetched lazily for visible cards).
#[derive(Debug, Clone, Default)]
pub struct CapeGalleryResult {
    /// Where this page starts (0: a fresh search).
    pub offset: usize,
    pub page: CapeGalleryPage,
    /// Already-cached `(texture hash, PNG)` entries found on disk without network fetches.
    pub cached_textures: Vec<(String, Vec<u8>)>,
}

impl Tasks {
    pub fn gallery_search(
        &self,
        request: u64,
        sort: GallerySort,
        query: String,
        category: String,
        offset: usize,
    ) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let cache = t.dirs().cache().join("arctic-looks");
            let result = cosmetics::gallery_in_collection(&base, sort, &query, &category, offset)
                .map(|page| {
                    let hashes = page.items.iter().map(|i| i.texture.clone()).collect();
                    let textures = in_parallel(hashes, |hash: String| {
                        let png = cached(&cache, &hash, || cosmetics::texture(&base, &hash))?;
                        Some((hash, png))
                    });
                    GalleryResult {
                        offset,
                        page,
                        textures,
                    }
                })
                .map_err(|e| friendly(&e.to_string()));
            t.send(Event::Gallery(request, result));
        });
    }

    /// Download a gallery skin (counting the use), optionally for an equip request.
    pub fn gallery_take(&self, item: GalleryItem, wear: Option<uuid::Uuid>) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let cache = t.dirs().cache().join("arctic-looks");
            let result = cosmetics::gallery_use(&base, &item.id)
                .and_then(
                    |hash| match cached(&cache, &hash, || cosmetics::texture(&base, &hash)) {
                        Some(png) => Ok(png),
                        None => cosmetics::texture(&base, &hash),
                    },
                )
                .map(|png| (item.name.clone(), png, item.variant()))
                .map_err(|e| friendly(&e.to_string()));
            t.send(Event::GalleryTaken(wear, result));
        });
    }

    pub fn gallery_share(&self, account: Account, png: Vec<u8>, variant: Variant, name: String) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = match cosmetics::token_for(t.dirs(), &base, &account) {
                Ok(token) => cosmetics::gallery_share(&base, &token, &png, variant, &name)
                    .map(|shared| (shared.id, name))
                    .map_err(share_fail),
                Err(e) => Err(ShareFail::Other(friendly(&e.to_string()))),
            };
            t.send(Event::GalleryShared(result));
        });
    }

    /// Ask where a shared skin is in review.
    pub fn gallery_review(&self, account: Account, id: String) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = cosmetics::token_for(t.dirs(), &base, &account)
                .and_then(|token| cosmetics::gallery_status(&base, &token, &id))
                .map(|s| s.status)
                .map_err(|e| friendly(&e.to_string()));
            t.send(Event::GalleryReview(id, result));
        });
    }

    pub fn gallery_report(&self, account: Account, id: String) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = cosmetics::token_for(t.dirs(), &base, &account)
                .and_then(|token| cosmetics::gallery_report(&base, &token, &id))
                .map(|()| t!("tasks.reported_thanks_for_keeping_the_gallery").to_owned())
                .map_err(|e| friendly(&e.to_string()));
            t.send(Event::GalleryDone(result));
        });
    }

    pub fn cape_gallery_search(
        &self,
        request: u64,
        sort: GallerySort,
        query: String,
        offset: usize,
    ) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let cache = t.dirs().cache().join("arctic-looks");
            let result = cosmetics::cape_gallery(&base, sort, &query, offset)
                .map(|maybe_page| {
                    maybe_page.map(|page| {
                        let cached_textures = page
                            .items
                            .iter()
                            .filter_map(|item| {
                                let valid = item.texture.len() == 40
                                    && item.texture.bytes().all(|b| b.is_ascii_hexdigit());
                                let bytes = valid
                                    .then(|| std::fs::read(cache.join(&item.texture)).ok())??;
                                Some((item.texture.clone(), bytes))
                            })
                            .collect();
                        CapeGalleryResult {
                            offset,
                            page,
                            cached_textures,
                        }
                    })
                })
                .map_err(|e| friendly(&e.to_string()));
            t.send(Event::CapeGallery(request, result));
        });
    }

    /// Lazily fetch textures for visible cape gallery cards (checking disk cache first).
    pub fn cape_gallery_textures(&self, hashes: Vec<String>) {
        if hashes.is_empty() {
            return;
        }
        self.run(move |t| {
            let base = cosmetics::base_url();
            let cache = t.dirs().cache().join("arctic-looks");
            let textures = in_parallel(hashes, |hash: String| {
                let png = cached(&cache, &hash, || cosmetics::texture(&base, &hash))?;
                Some((hash, png))
            });
            t.send(Event::CapeGalleryTextures(textures));
        });
    }

    /// Count a use on a cape gallery item and return its `(texture hash, PNG)` for equipping.
    pub fn cape_gallery_take(&self, item: CapeGalleryItem, wear: Option<uuid::Uuid>) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let cache = t.dirs().cache().join("arctic-looks");
            let result = cosmetics::cape_gallery_use(&base, &item.id)
                .and_then(|hash| {
                    let png = match cached(&cache, &hash, || cosmetics::texture(&base, &hash)) {
                        Some(png) => png,
                        None => cosmetics::texture(&base, &hash)?,
                    };
                    Ok((hash, png))
                })
                .map_err(|e| friendly(&e.to_string()));
            t.send(Event::CapeGalleryTaken(wear, result));
        });
    }

    /// Share one of the player's own capes (its texture hash) under `name`.
    pub fn cape_gallery_share(&self, account: Account, hash: String, name: String) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = match cosmetics::token_for(t.dirs(), &base, &account) {
                Ok(token) => cosmetics::cape_gallery_share(
                    &base,
                    &token,
                    CapeShareSource::Hash(&hash),
                    &name,
                )
                .map(|shared| (shared.id, name))
                .map_err(share_fail),
                Err(e) => Err(ShareFail::Other(friendly(&e.to_string()))),
            };
            t.send(Event::CapeGalleryShared(result));
        });
    }

    /// Ask where a shared cape is in review.
    pub fn cape_gallery_review(&self, account: Account, id: String) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = cosmetics::token_for(t.dirs(), &base, &account)
                .and_then(|token| cosmetics::cape_gallery_status(&base, &token, &id))
                .map(|s| s.status)
                .map_err(|e| friendly(&e.to_string()));
            t.send(Event::CapeGalleryReview(id, result));
        });
    }

    pub fn cape_gallery_report(&self, account: Account, id: String) {
        self.run(move |t| {
            let base = cosmetics::base_url();
            let result = cosmetics::token_for(t.dirs(), &base, &account)
                .and_then(|token| cosmetics::cape_gallery_report(&base, &token, &id))
                .map(|()| t!("tasks.reported_thanks_for_keeping_the_gallery").to_owned())
                .map_err(|e| friendly(&e.to_string()));
            t.send(Event::CapeGalleryReported(id, result));
        });
    }
}

/// Why sharing a skin failed, as the name dialog needs it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ShareFail {
    /// The server refused the skin (400): its `code` and message.
    Refused { code: String, message: String },
    /// Anything else, ready for a toast.
    Other(String),
}

fn share_fail(e: cosmetics::GalleryShareError) -> ShareFail {
    match e {
        cosmetics::GalleryShareError::Refused { code, message } => {
            ShareFail::Refused { code, message }
        }
        cosmetics::GalleryShareError::Other(e) => ShareFail::Other(friendly(&e.to_string())),
    }
}

fn friendly(e: &str) -> String {
    if e.starts_with("network error") {
        log::info!("gallery: {e}");
        t!("tasks.cant_reach_the_arctic_gallery_right_now").into()
    } else {
        e.to_owned()
    }
}
