//! End-to-end check of Arctic accounts against a running Arctic server (a local test one):
//! two "PCs" (two data folders) sign up, sign in, move an old offline name in, and sync.
//!
//! Start the server with `ARCTIC_MAIL_LOG=1` (codes go to its log), then:
//! `cargo run -p arctic-core --example account_e2e -- http://127.0.0.1:18471 /path/to/server.log`

use arctic_core::arctic_account::{self as account, SignIn};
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

    // PC A: sign up with a recovery address and confirm it.
    let info = account::register(&a, &base, &login, password, Some(&email)).unwrap();
    assert_eq!(info.login, login);
    assert!(
        info.email_codes,
        "the test server should have mail logging on"
    );
    account::verify_email(&a, &base, &mailed_code(&log, &email)).unwrap();
    let info = account::refresh(&a, &base).unwrap();
    assert!(
        info.email.is_some() && info.email_pending.is_none(),
        "{info:?}"
    );
    step("sign up, recovery address confirmed by mailed code");

    // A name inside the account signs in to cosmetics/friends through the account.
    let steve = account::add_name(&a, &base, "Steve").unwrap();
    let steve_local = offline::in_account(&steve.id, &steve.name).unwrap();
    let token = cosmetics::token_for(&a, &base, &steve_local).unwrap();
    let profile = friends::profile(&base, &token).unwrap();
    step("in-game name added; its cosmetics token works (friends profile loads)");

    // An old offline name (claimed by a key on this PC) moves into the account.
    let old_name = format!("Old_{tag}");
    let legacy = offline::create(&old_name).unwrap();
    let legacy_token = cosmetics::token_for(&a, &base, &legacy).unwrap();
    let old_code = friends::profile(&base, &legacy_token).unwrap().code;
    let moved = account::adopt(&a, &base, &legacy_token).unwrap();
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
    let session = account::sync_token(&a, &base, None).unwrap();
    let synced = account::sync_all(&a, &base, &session, &a_settings).unwrap();
    assert!(synced.settings.is_none() && synced.elsewhere.is_empty());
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
    let SignIn::Done(info_b) =
        account::sign_in(&b, &base, &login, password, None, Some(&code)).unwrap()
    else {
        panic!("sign-in with the mailed code should finish");
    };
    // (Names added within one second come back in either order.)
    let mut names: Vec<&str> = info_b.identities.iter().map(|i| &*i.name).collect();
    names.sort_unstable();
    assert_eq!(names, [&*old_name, "Steve"]);
    step("PC B signed in with password + mailed code; both names are there");

    // PC B gets A's settings (not A's memory choice) and sees A's instance.
    let b_settings = Settings::default();
    let session_b = account::sync_token(&b, &base, None).unwrap();
    let synced = account::sync_all(&b, &base, &session_b, &b_settings).unwrap();
    let got = synced.settings.expect("settings from PC A");
    assert_eq!(got.language, "tr");
    assert_eq!(got.discord_presence, a_settings.discord_presence);
    assert_eq!(got.max_memory_mb, b_settings.max_memory_mb);
    assert_eq!(synced.elsewhere.len(), 1);
    assert_eq!(synced.elsewhere[0].name, "Cloud Test");
    let (installed, skipped) =
        account::install_cloud_instance(&b, &synced.elsewhere[0], &|_| {}).unwrap();
    assert!(skipped.is_empty());
    assert_eq!(installed.version.as_deref(), Some("1.21.1"));
    let again = account::sync_all(&b, &base, &session_b, &got).unwrap();
    assert!(
        again.settings.is_none() && again.elsewhere.is_empty(),
        "{again:?}"
    );
    step("PC B received settings and installed the synced instance");

    // A change on B reaches A; removing the instance on B does not remove A's.
    let mut b_changed = got.clone();
    b_changed.language = "de".into();
    account::sync_all(&b, &base, &session_b, &b_changed).unwrap();
    let back = account::sync_all(&a, &base, &session, &a_settings).unwrap();
    let back = back.settings.expect("settings from PC B");
    assert_eq!(back.language, "de");
    assert_eq!(back.max_memory_mb, 8192);
    step("a later change on PC B reached PC A, which kept its own memory setting");

    // The same name in a second account is its own player.
    let other = pc("pc-d");
    account::register(&other, &base, &format!("e2e2_{tag}"), password, None).unwrap();
    let steve2 = account::add_name(&other, &base, "Steve").unwrap();
    assert_ne!(steve2.id, steve.id);
    let token2 = cosmetics::token_for(
        &other,
        &base,
        &offline::in_account(&steve2.id, "Steve").unwrap(),
    )
    .unwrap();
    assert_ne!(friends::profile(&base, &token2).unwrap().code, profile.code);
    step("a second account uses the same in-game name as a separate player");

    // Changing the password on B signs A out.
    account::change_password(&b, &base, password, "a brand new password").unwrap();
    assert!(account::refresh(&a, &base).is_err());
    assert!(account::signed_in(&a, &base).is_none());
    assert!(account::refresh(&b, &base).is_ok());
    step("password change on PC B signed PC A out");

    account::sign_out(&b, &base).unwrap();
    assert!(account::signed_in(&b, &base).is_none());
    let _ = std::fs::remove_dir_all(&work);
    println!("ALL OK");
}
