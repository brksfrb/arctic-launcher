# fix/msa-refresh-hardening
Head: 46cfe2bc (pushed to origin/fix/msa-refresh-hardening; no PR opened)

Files: arctic-core error.rs, auth/mod.rs, auth/microsoft/{mod,oauth}.rs; arctic-app app.rs, tasks.rs,
skin_tasks.rs, ui/accounts.rs; locales/*/accounts.json (14 languages, 2 keys each).

Results: cargo fmt --check clean; clippy -D warnings (core, app, cli, all targets) clean;
tests pass: core 599, app 111 (incl. translations_match_english), cli 4. Unit tests only,
no real Microsoft endpoints, no live app run, no deploy.

Notes
- Chat/friends error text for a dead login is core's English Display ("your Microsoft login expired, sign in again");
  the card, hover text and Play toast are localized.
- CLI `ensure_fresh` also saves the retired state to accounts.json.

Try it: in accounts.json set one Microsoft account's `"relogin": true` and `"refresh_token": ""`
(app closed). Accounts tab shows a red "Sign in again" pill on that card; clicking the card, or
pressing Play with it active, opens Microsoft sign-in. After signing in the pill is gone.
