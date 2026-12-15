//! End-to-end check of Arctic accounts against a running Arctic server (a local test one):
//! two "PCs" (two data folders) sign up, sign in, move an old offline name in, and sync.
//!
//! Start the server with `ARCTIC_MAIL_LOG=1` (codes go to its log), then:
//! `cargo run -p arctic-core --example account_e2e -- http://127.0.0.1:18471 /path/to/server.log`

use arctic_core::arctic_account::{self as account, Generation, SignIn};
use arctic_core::auth::offline;
use arctic_core::instances::{self, Loader};
use arctic_core::settings::Settings;
use arctic_core::storage::DataDirs;
use arctic_core::{cosmetics, friends};

fn mailed_code(log: &str, to: &str) -> String {
    // The server needs a moment to write the line.
    for _ in 0..50 {
        let text = std::fs::read_to_string(log).unwrap_or_default();
        let found = text
            .lines()
            .rev()
            .find(|l| l.contains(&format!("mail to {to}:")))
            .and_then(|l| l.split("code: ").nth(1))
            .map(|rest| rest.chars().take(6).collect::<String>());
        if let Some(code) = found.filter(|c| c.len() == 6) {
            return code;
        }
        std::thread::sleep(std::time::Duration::from_millis(100));
    }
    panic!("no code for {to} in {log}");
}

fn step(what: &str) {
    println!("ok  {what}");
}

fn main() {
    let mut args = std::env::args().skip(1);
    let base = args.next().expect("server URL");
    let log = args.next().expect("server log path");
    let tag = &uuid::Uuid::new_v4().simple().to_string()[..8];
    let login = format!("e2e_{tag}");
    let email = format!("{login}@example.com");
    let password = "correct horse battery";
    let work = std::env::temp_dir().join(format!("arctic-account-e2e-{tag}"));
    let pc = |name: &str| {
        let dir = work.join(name);
        std::fs::create_dir_all(&dir).unwrap();
        DataDirs::new(dir)
    };
    let (a, b, c) = (pc("pc-a"), pc("pc-b"), pc("pc-c"));
    let generation = Generation::default();

    // PC A: sign up with a recovery address and confirm it.
    let signed_in = account::register(&a, &base, &login, password, Some(&email), None).unwrap();
    signed_in.remember(&a).unwrap();
    let info = signed_in.info;
    assert_eq!(info.login, login);
    assert!(
        info.email_codes,
        "the test server should have mail logging on"
    );
    let session_a = account::account_session(&a, &base, &generation).unwrap();
    session_a.verify_email(&mailed_code(&log, &email)).unwrap();
    let info = account::refresh(&a, &base, &generation).unwrap();
    assert!(
        info.email.is_some() && info.email_pending.is_none(),
        "{info:?}"
    );
    step("sign up, recovery address confirmed by mailed code");

    // A name inside the account signs in to cosmetics/friends through the account.
    let pixel = session_a.add_name("Pixel_01").unwrap();
    let pixel_local = offline::in_account(&pixel.id, &pixel.name).unwrap();
    let token = cosmetics::token_for(&a, &base, &pixel_local).unwrap();
    let profile = friends::profile(&base, &token).unwrap();
    step("in-game name added; its cosmetics token works (friends profile loads)");

    // An old offline name (claimed by a key on this PC) moves into the account.
    let old_name = format!("Old_{tag}");
    let legacy = offline::create(&old_name).unwrap();
    let legacy_token = cosmetics::token_for(&a, &base, &legacy).unwrap();
    let old_code = friends::profile(&base, &legacy_token).unwrap().code;
    let moved = session_a.claim_offline_name(&legacy).unwrap();
    assert_eq!(moved.kind, "legacy");
    assert_eq!(moved.id, legacy.uuid);
    // It joined the account's friends profile, and another PC's key can't claim the name.
    let mut legacy_in = legacy.clone();
    legacy_in.arctic = Some(moved.id.clone());
    let merged =
        friends::profile(&base, &cosmetics::token_for(&a, &base, &legacy_in).unwrap()).unwrap();
    assert_eq!(
        merged.code, profile.code,
        "old profile {old_code} should have merged"
    );
    // (Asked of the server directly: in one process the launcher reuses the session it has.)
    let claim = arctic_core::net::agent()
        .post(&format!("{base}/v1/auth/offline"))
        .config()
        .http_status_as_error(false)
        .build()
        .send_json(serde_json::json!({"name": old_name, "key": "ab".repeat(32)}))
        .unwrap();
    assert_eq!(claim.status().as_u16(), 403);
    let _ = &c;
    step("old offline name moved in; its key no longer claims it elsewhere");

    // A guest never signs in anywhere.
    let guest = offline::guest("Guesty").unwrap();
    assert_eq!(
        cosmetics::token_for(&a, &base, &guest)
            .unwrap_err()
            .to_string(),
        cosmetics::GUEST
    );
    step("guest gets no session");

    // PC A syncs its settings and an instance.
    let a_settings = Settings {
        language: "tr".into(),
        max_memory_mb: 8192,
        discord_presence: !Settings::default().discord_presence,
        ..Default::default()
    };
    instances::create(&a, "Cloud Test", "1.21.1", Loader::Vanilla).unwrap();
    let session = account::arctic_sync_session(&a, &base).unwrap();
    let synced = account::sync_all(&a, &session, &generation, &a_settings).unwrap();
    assert!(synced.settings.unwrap().is_none() && synced.elsewhere.unwrap().is_empty());
    step("PC A uploaded settings and its instance list");

    // PC B: the password alone isn't enough (recovery address set): a mailed code is needed.
    assert!(account::sign_in(&b, &base, &login, "wrong password!", None, None).is_err());
    let SignIn::NeedEmailCode(masked) =
        account::sign_in(&b, &base, &login, password, None, None).unwrap()
    else {
        panic!("expected a mailed code to be required");
    };
    assert!(masked.contains("***"), "{masked}");
    let code = mailed_code(&log, &email);
    let SignIn::Done(signed_in_b) =
        account::sign_in(&b, &base, &login, password, None, Some(&code)).unwrap()
    else {
        panic!("sign-in with the mailed code should finish");
    };
    signed_in_b.remember(&b).unwrap();
    let info_b = signed_in_b.info;
    // (Names added within one second come back in either order.)
    let mut names: Vec<&str> = info_b.identities.iter().map(|i| &*i.name).collect();
    names.sort_unstable();
    assert_eq!(names, [&*old_name, "Pixel_01"]);
    step("PC B signed in with password + mailed code; both names are there");

    // PC B gets A's settings (not A's memory choice) and sees A's instance.
    let b_settings = Settings::default();
    let session_b = account::arctic_sync_session(&b, &base).unwrap();
    let synced = account::sync_all(&b, &session_b, &generation, &b_settings).unwrap();
    let mut got = b_settings.clone();
    synced
        .settings
        .unwrap()
        .expect("settings from PC A")
        .apply(&b, &generation, &mut got)
        .unwrap();
    let elsewhere = synced.elsewhere.unwrap();
    assert_eq!(got.language, "tr");
    assert_eq!(got.discord_presence, a_settings.discord_presence);
    assert_eq!(got.max_memory_mb, b_settings.max_memory_mb);
    assert_eq!(elsewhere.len(), 1);
    assert_eq!(elsewhere[0].name, "Cloud Test");
    let (installed, skipped) =
        account::install_cloud_instance(&b, &session_b.owner, &generation, &elsewhere[0], &|_| {})
            .unwrap();
    assert!(skipped.is_empty());
    assert_eq!(installed.version.as_deref(), Some("1.21.1"));
    let again = account::sync_all(&b, &session_b, &generation, &got).unwrap();
    assert!(again.settings.unwrap().is_none() && again.elsewhere.unwrap().is_empty());
    step("PC B received settings and installed the synced instance");

    // A change on B reaches A; removing the instance on B does not remove A's.
    let mut b_changed = got.clone();
    b_changed.language = "de".into();
    account::sync_all(&b, &session_b, &generation, &b_changed)
        .unwrap()
        .settings
        .unwrap();
    let back = account::sync_all(&a, &session, &generation, &a_settings).unwrap();
    let mut downloaded = a_settings.clone();
    back.settings
        .unwrap()
        .expect("settings from PC B")
        .apply(&a, &generation, &mut downloaded)
        .unwrap();
    let back = downloaded;
    assert_eq!(back.language, "de");
    assert_eq!(back.max_memory_mb, 8192);
    step("a later change on PC B reached PC A, which kept its own memory setting");

    // The same name in a second account is its own player.
    let other = pc("pc-d");
    account::register(&other, &base, &format!("e2e2_{tag}"), password, None, None)
        .unwrap()
        .remember(&other)
        .unwrap();
    let pixel2 = account::account_session(&other, &base, &generation)
        .unwrap()
        .add_name("Pixel_01")
        .unwrap();
    assert_ne!(pixel2.id, pixel.id);
    let token2 = cosmetics::token_for(
        &other,
        &base,
        &offline::in_account(&pixel2.id, "Pixel_01").unwrap(),
    )
    .unwrap();
    assert_ne!(friends::profile(&base, &token2).unwrap().code, profile.code);
    step("a second account uses the same in-game name as a separate player");

    // Changing the password on B signs A out.
    account::account_session(&b, &base, &generation)
        .unwrap()
        .change_password(password, "a brand new password")
        .unwrap();
    assert!(account::refresh(&a, &base, &generation).is_err());
    assert!(account::signed_in(&a, &base).is_none());
    assert!(account::refresh(&b, &base, &generation).is_ok());
    step("password change on PC B signed PC A out");

    let (logout, saved) = account::begin_sign_out(&b, &base);
    saved.unwrap();
    logout.revoke(&b).unwrap();
    assert!(account::signed_in(&b, &base).is_none());
    let _ = std::fs::remove_dir_all(&work);
    println!("ALL OK");
}
