# :encrogram-secured-ui

Android library (Java). Depends on `:TMessagesProj` (look and scaffolding only) and `:encrogram-core` (the `SecuredEngine` contract).
All Secured screens and the "Telegram | Secured" control live here. Telegram's own code only calls in through `EncrogramHooks`.

## What is in it (`src/main/java/app/encrogram/secured`)
- `SecuredUi` - entry point: `install(app, engineProvider)` registers the hooks, owns the single engine, passes deep links.
- `SecuredHooks` - implements `EncrogramHooks.Hooks` (the targets of the upstream one-liners).
- `EncrogramChatsHost` - two-page Chats container: Telegram's `DialogsActivity` (untouched) and `SecuredDialogsActivity`. Tap-only fade-through switching.
- `ChatsSwitcherView` (+ `LockIcon`) - the "Telegram | Secured" pill, 36 dp in a 48 dp touch area, TalkBack labels per tab.
- `SecuredDialogsActivity` - profile setup, engine states, chat list (DialogCell via CustomDialog), empty state, FAB.
- `SecuredSheets` - invite sheet (Copy, Share) and connect sheet (checkLink, readable errors).
- `SecuredChatActivity` (+ `SecuredMessageMapper`, `SecuredChatResources`, `SecuredReactionsView`) - chat screen: Telegram's `ChatMessageCell` through the one text mapper, ticks, reactions, composer from `EditTextCaption` + `ChatActivityEnterView.SendButton`.
- `SecuredWelcomeActivity` - logged-out start screen (`SecuredHooks.loggedOutIntro`): "Continue with Telegram" opens Telegram's intro on top (Back returns), "Continue without Telegram" saves Secured-only in our own prefs and replaces it with the standalone list.
- Standalone mode: `new SecuredDialogsActivity()` (no host) is the root screen when Telegram is logged out. Its switcher is satisfied locally (Secured selected; tapping Telegram opens login above it). It consumes deep links and notification taps itself; `SecuredBackgroundPrompt` is the first-use background setup shared with `EncrogramChatsHost`.
- `SecuredResourcesProvider` - Encro Indigo overrides, Secured screens only. `Kit` - small view helpers.
- Strings: `res/values/secured_strings.xml` (plain Android resources).

### Product v1 additions (28 November 2026, fork branch `encrogram/v1`)
- Formatting: `SecuredTextEntities` turns the engine's `FormattedText` into bubble entities (titled links go through "Open link?" with the real address; secret runs use Telegram's spoiler drawing, also in media captions and the viewer). `SecuredMarkdownWriter` plus the menu in `SecuredComposerEditText` send SimpleX markdown. An edit restores the styles only when they round-trip to the sent text, and the Create-link dialog is our own secured one.
- Safety: `SecuredReportSheet` (report a group message to its moderators), block items in `SecuredGroupInfoActivity` (hide for me, block for everyone) and "Block and delete" in `SecuredContactInfoActivity`, `SecuredTermsSheet` (once, before the first create, restore, connect or join), "Delete Secured profile" plus `SecuredLicencesActivity` and the version row in `SecuredSettingsActivity`.
- `SecuredMyLinkActivity` (create, copy, share, QR, delete the personal link) and `SecuredRequestsSheet` (accept or reject each contact request; nothing is accepted on its own).
- `SecuredQrSheet` for invites and group links. Keep messages, plus the backup size against its limit, in `SecuredSettingsActivity` and `SecuredBackupSettingsActivity`.
- Strings: `secured_format_strings.xml`, `secured_safety_strings.xml`, `secured_mylink_strings.xml`, `secured_qr_strings.xml`, `secured_retention_strings.xml`. The recovery phrase keeps its wallet-style wording (no server, upload or backup-time words).
- `SecuredWebUrl`: the one rule for a tappable web address (http or https, no user info before the host, no backslash, a valid IDN host); "Open link?" shows, copies and opens the host in punycode. `SecuredMessageMapper.isCollapsed` (deleted or blocked) gates reply, swipe, forward, copy and the menu. Past 80 entities, secret runs become ▒ in the text, because Telegram draws spoilers for only the first 100 spans of a layout.
- Report to Encrogram and Send feedback (A4): `SecuredAbuseReport` builds a `mailto:` draft with only what the reporter ticks, `SecuredAbuseSheet` shows it; both are hidden while `SecuredUi.setReportAddress` got no valid address (`SECURED_ABUSE_EMAIL`). `SecuredSpokenText` gives screen readers the mapper's masked text (D1). `SecuredUi.markBlockChanged` reloads open lists and chats after a block (D2). Delete Secured profile shows a progress dialog.
- Privacy policy row (Play: the policy must be reachable in the app): Settings > About opens `SECURED_PRIVACY_URL` from `encrogram/secured.properties` in the browser through `SecuredSheets.openOutside` (the same path as "Open link?" in chats, never Telegram's Browser or our own app). `SecuredWebUrl.ownPage` accepts only a plain https address; otherwise the row is hidden.
- `@names` (route A): `SecuredNameInput` picks the Connect sheet's path (link, name, bad name); a found name goes into the same check-then-connect code as a pasted link. On My link, `SecuredNameSection` draws "Your @name" from explicit states (`SecuredNameState`: loading, none, requested, active, elsewhere, check failed, hidden), `SecuredNameSheet` checks a label, and `SecuredNameMail` builds the request and removal mail drafts. Everything is hidden while the engine says names are off. Strings: `secured_names_strings.xml`, `secured_report_strings.xml`.
- Known limits: a tap on the combined notification resumes the screen the app was on; Copy puts a secret on the clipboard in clear, as Telegram does with spoilers (owner decision).

## How it connects
`:Encrogram_App` -> `EncrogramApplication.onCreate` -> `SecuredUi.install` -> `EncrogramHooks.install(SecuredHooks)`.
Upstream hooks (see `encrogram/app/README.md` for file:line list) call `wrapChats`, `chatsTitle`, `routeTitleOverlay`, `storiesTitleView`, `storiesTitleVisibility`.
The engine is created and started lazily when the Secured page is first resumed.

## Open items
Open work lives in `docs/tasks.md` (workspace root) and `research/gaps-audit.md`; the old TODO list here was
written before the first compile and is gone. Still open in this module: media (step 5), the composer's emoji
panel, partial text selection, message info, and a device check of the share-sheet exclusion.
