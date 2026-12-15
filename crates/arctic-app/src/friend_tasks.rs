//! Background jobs for friends: refresh the profile and friend list (which
//! also tells the Arctic server the launcher is open), and each action.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use arctic_core::auth::Account;
use arctic_core::friends::{self, InviteTo, Overview, Profile, Settings};
use arctic_core::{Result, cosmetics};

use crate::tasks::{Event, Tasks};
use crate::ui::arctic_access::Request;
use crate::{t, tf};
/// Something the player did on the Friends page.
#[derive(Debug, Clone)]
pub enum FriendAction {
    Request(String),
    Accept(String),
    /// Decline, cancel or unfriend.
    Remove(String),
    Invite(String, InviteTo),
    Dismiss(String),
    Update(Option<String>, Settings),
    /// Link another of the player's own accounts into their profile.
    Link(Account),
    Unlink(String),
    /// Make a recovery code (shown once; offline accounts only).
    #[cfg(feature = "offline-accounts")]
    NewRecovery,
    /// Bring an offline profile to this PC with its recovery code.
    Recover(String),
    DiscordUnlink,
}

pub(crate) enum DiscordAction {
    Link,
    Recover,
}

pub(crate) enum DiscordLoginEvent {
    LinkReady(String),
    BrowserOpenResult { failed: bool },
    Finished(crate::tasks::Outcome<String>),
}

/// How long a Discord login may take in the browser, and how often it is asked about.
const DISCORD_WAIT: Duration = Duration::from_secs(10 * 60);
const DISCORD_POLL: Duration = Duration::from_secs(2);

impl Tasks {
    fn arctic_token(&self, account: Account) -> Result<(String, String)> {
        let account = self.fresh_account(account)?;
        let base = cosmetics::base_url();
        let token = cosmetics::token_for(self.dirs(), &base, &account)?;
        Ok((base, token))
    }

    /// The profile and friends; also "the launcher is open".
    pub fn friends_refresh(&self, account: Account, request: Request) {
        self.run(move |t| {
            if !t.arctic_generation.is_current() {
                return;
            }
            let account_id = account.id.clone();
            let arctic_id = account.arctic.clone();
            let result = (|| {
                let (base, token) = t.arctic_token(account)?;
                friends::presence(&base, &token)?;
                Ok::<_, arctic_core::Error>((
                    friends::profile(&base, &token)?,
                    friends::overview(&base, &token)?,
                ))
            })()
            .map_err(|e| e.to_string());
            t.send(Event::Friends {
                generation: t.arctic_generation.clone(),
                account_id,
                arctic_id,
                request,
                result,
            });
        });
    }

    pub fn friends_action(&self, account: Account, action: FriendAction) {
        self.run(move |t| {
            match &action {
                #[cfg(feature = "offline-accounts")]
                FriendAction::NewRecovery => {
                    let code = t
                        .arctic_token(account.clone())
                        .and_then(|(base, token)| friends::new_recovery(&base, &token))
                        .inspect(|code| cosmetics::remember_recovery_code(t.dirs(), &account, code))
                        .map_err(|e| e.to_string());
                    t.send(Event::RecoveryCode(code));
                }
                // Before any sign-in: the name belongs to the old PC's key.
                FriendAction::Recover(code) => {
                    let base = cosmetics::base_url();
                    let result = cosmetics::recover_offline(t.dirs(), &base, &account, code)
                        .map(|()| t!("tasks.your_profile_and_friends_are_here_now").to_owned())
                        .map_err(|e| e.to_string());
                    t.send(Event::FriendDone(result));
                }
                _ => {
                    let result = t
                        .friend_action_blocking(account.clone(), &action)
                        .map_err(|e| e.to_string());
                    t.send(Event::FriendDone(result));
                }
            }
            t.send(Event::FriendsRefresh(t.player_session(&account)));
        });
    }

    pub(crate) fn discord_login(
        &self,
        account: Account,
        action: DiscordAction,
        cancel: Arc<AtomicBool>,
    ) {
        let deadline = Instant::now() + DISCORD_WAIT;
        self.run(move |t| {
            if cancel.load(Ordering::Relaxed) {
                return;
            }
            let result = match action {
                DiscordAction::Link => t.discord_link(&account, &cancel, deadline),
                DiscordAction::Recover => t.discord_recover(&account, &cancel, deadline),
            };
            if cancel.load(Ordering::Relaxed) {
                return;
            }
            let result = match result {
                Ok(None) => return,
                Ok(Some(message)) => Ok(message),
                Err(e) => Err(e.to_string()),
            };
            t.send(Event::DiscordLogin(
                cancel,
                DiscordLoginEvent::Finished(result),
            ));
            t.send(Event::FriendsRefresh(t.player_session(&account)));
        });
    }

    /// Link the profile to a Discord account: open the login, then wait for the browser to finish it.
    fn discord_link(
        &self,
        account: &Account,
        cancel: &Arc<AtomicBool>,
        deadline: Instant,
    ) -> Result<Option<String>> {
        let (base, token) = self.arctic_token(account.clone())?;
        let login = friends::discord_link_start(&base, &token)?;
        self.wait_for_discord_login(&login.url, cancel, deadline, || {
            Ok(friends::discord_result(&base, &login)?.map(|answer| {
                let name = answer["discord"]
                    .as_str()
                    .unwrap_or(t!("tasks.your_discord_account"));
                tf!("tasks.discord_linked", name = name)
            }))
        })
    }

    /// An offline account on a new PC: the Discord login linked to its profile brings it here.
    fn discord_recover(
        &self,
        account: &Account,
        cancel: &Arc<AtomicBool>,
        deadline: Instant,
    ) -> Result<Option<String>> {
        let base = cosmetics::base_url();
        let restore = cosmetics::discord_restore_start(&base, account)?;
        self.wait_for_discord_login(&restore.login.url, cancel, deadline, || {
            Ok(
                cosmetics::discord_restore_poll(self.dirs(), &base, account, &restore)?
                    .then(|| t!("tasks.your_profile_and_friends_are_here_now").to_owned()),
            )
        })
    }

    fn wait_for_discord_login(
        &self,
        url: &str,
        cancel: &Arc<AtomicBool>,
        deadline: Instant,
        mut poll: impl FnMut() -> Result<Option<String>>,
    ) -> Result<Option<String>> {
        if cancel.load(Ordering::Relaxed) {
            return Ok(None);
        }
        if Instant::now() < deadline {
            let url = url.to_owned();
            self.send(Event::DiscordLogin(
                cancel.clone(),
                DiscordLoginEvent::LinkReady(url.clone()),
            ));
            let cancel = cancel.clone();
            self.run(move |t| {
                if !cancel.load(Ordering::Relaxed) && Instant::now() < deadline {
                    let failed = open::that_detached(url).is_err();
                    t.send(Event::DiscordLogin(
                        cancel,
                        DiscordLoginEvent::BrowserOpenResult { failed },
                    ));
                }
            });
        }
        while Instant::now() < deadline {
            std::thread::sleep(
                DISCORD_POLL.min(deadline.saturating_duration_since(Instant::now())),
            );
            if cancel.load(Ordering::Relaxed) {
                return Ok(None);
            }
            if Instant::now() >= deadline {
                break;
            }
            if let Some(message) = poll()? {
                return Ok(Some(message));
            }
        }
        Err(arctic_core::Error::Other(
            t!("tasks.the_discord_login_took_too_long_try_again").into(),
        ))
    }

    /// What happened, in words for a toast (empty = nothing to say).
    fn friend_action_blocking(&self, account: Account, action: &FriendAction) -> Result<String> {
        let (base, token) = self.arctic_token(account)?;
        Ok(match action {
            #[cfg(feature = "offline-accounts")]
            FriendAction::NewRecovery => String::new(),
            FriendAction::Recover(_) => String::new(),
            FriendAction::DiscordUnlink => {
                friends::discord_unlink(&base, &token)?;
                t!("tasks.discord_unlinked").to_owned()
            }
            FriendAction::Request(who) => {
                let r = friends::request(&base, &token, who)?;
                if r.friends {
                    tf!("tasks.you_and_are_friends_now", name = r.name)
                } else {
                    tf!("tasks.asked_to_be_friends", name = r.name)
                }
            }
            FriendAction::Accept(id) => {
                friends::accept(&base, &token, id)?;
                t!("tasks.friend_added").into()
            }
            FriendAction::Remove(id) => {
                friends::remove(&base, &token, id)?;
                String::new()
            }
            FriendAction::Invite(id, to) => {
                friends::invite(&base, &token, id, to)?;
                t!("tasks.invite_sent").into()
            }
            FriendAction::Dismiss(id) => {
                friends::dismiss(&base, &token, id)?;
                String::new()
            }
            FriendAction::Update(name, settings) => {
                friends::update(&base, &token, name.as_deref(), settings)?;
                t!("tasks.saved").into()
            }
            FriendAction::Link(other) => {
                let (_, other_token) = self.arctic_token(other.clone())?;
                friends::link(&base, &token, &other_token)?;
                tf!("tasks.linked", username = other.username)
            }
            FriendAction::Unlink(uuid) => {
                friends::unlink(&base, &token, uuid)?;
                t!("tasks.unlinked").into()
            }
        })
    }
}

/// Results the Friends page shows.
pub type FriendsView = (Profile, Overview);

impl Tasks {
    /// The conversation with a friend (and mark it read).
    pub fn chat_open(&self, account: Account, friend: String, request: Request) {
        self.run(move |t| {
            let result = t
                .arctic_token(account)
                .and_then(|(base, token)| {
                    let list = friends::history(&base, &token, &friend, None)?;
                    friends::mark_read(&base, &token, &friend)?;
                    Ok(list)
                })
                .map_err(|e| e.to_string());
            t.send(Event::ChatHistory(friend, request, result));
        });
    }

    pub fn chat_send(&self, account: Account, friend: String, request: Request, text: String) {
        self.run(move |t| {
            let owner = t.player_session(&account);
            let result = t
                .check_chat_session()
                .and_then(|()| t.arctic_token(account))
                .and_then(|(base, token)| {
                    t.check_chat_session()?;
                    friends::send(&base, &token, &friend, &text)
                })
                .map_err(|e| e.to_string());
            t.send(Event::ChatSent(owner, friend, request, result));
        });
    }

    fn check_chat_session(&self) -> Result<()> {
        if self.arctic_generation.is_current() {
            Ok(())
        } else {
            Err(arctic_core::Error::ArcticSignedOut)
        }
    }

    /// Messages newer than `after`; `read_from` is the open chat (marked read).
    pub fn chat_poll(&self, account: Account, after: i64, read_from: Option<String>) {
        self.run(move |t| {
            let key = t.player_session(&account);
            let result = t
                .arctic_token(account)
                .and_then(|(base, token)| {
                    let list = friends::new_messages(&base, &token, after)?;
                    if let Some(f) = read_from.filter(|f| list.iter().any(|m| &m.from == f)) {
                        friends::mark_read(&base, &token, &f)?;
                    }
                    Ok(list)
                })
                .map_err(|e| e.to_string());
            t.send(Event::ChatNew(key, after, result));
        });
    }
}

/// Widths tried when shrinking a screenshot to send (largest first).
const SEND_WIDTHS: [u32; 3] = [1280, 960, 720];

impl Tasks {
    /// Shrink a screenshot, upload it and send it to a friend.
    pub fn chat_send_image(
        &self,
        account: Account,
        friend: String,
        request: Request,
        path: std::path::PathBuf,
    ) {
        self.run(move |t| {
            let owner = t.player_session(&account);
            let result = (|| {
                t.check_chat_session()?;
                let png = shrink_png(&path).map_err(arctic_core::Error::Other)?;
                let (base, token) = t.arctic_token(account)?;
                t.check_chat_session()?;
                let id = friends::upload(&base, &token, &png)?;
                t.check_chat_session()?;
                friends::send_with(&base, &token, &friend, "", Some(&id))
            })()
            .map_err(|e| e.to_string());
            t.send(Event::ChatSent(owner, friend, request, result));
        });
    }

    /// A screenshot from a chat, to show it.
    pub fn chat_image(&self, account: Account, id: String) {
        self.run(move |t| {
            let result = t
                .arctic_token(account)
                .and_then(|(base, token)| friends::image(&base, &token, &id))
                .map_err(|e| e.to_string());
            t.send(Event::ChatImage(id, result));
        });
    }
}

/// The screenshot as a PNG small enough to send.
fn shrink_png(path: &std::path::Path) -> std::result::Result<Vec<u8>, String> {
    let img = image::open(path).map_err(|e| tf!("tasks.couldnt_read_that_screenshot", e = e))?;
    for width in SEND_WIDTHS {
        let small = if img.width() > width {
            img.resize(width, u32::MAX, image::imageops::FilterType::Triangle)
        } else {
            img.clone()
        };
        let mut out = std::io::Cursor::new(Vec::new());
        small
            .write_to(&mut out, image::ImageFormat::Png)
            .map_err(|e| e.to_string())?;
        let bytes = out.into_inner();
        if bytes.len() <= friends::MAX_UPLOAD {
            return Ok(bytes);
        }
    }
    Err("that screenshot is too big to send".into())
}
