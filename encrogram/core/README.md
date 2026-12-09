# :encrogram-core — the Secured engine

Implements `app.encrogram.core.api.SecuredEngine` over the embedded SimpleX chat core (simplex-chat
7.1.4.0, from the official v7.1.4 stable release; v7.0.4 before product v1). Kotlin Android library. It has **no dependency on Telegram code**
(`:TMessagesProj`): it is meant to become the shared core.

Scope (v2, text): one local profile, one-time invite links, 1:1 text chats with reply, edit, delete (for me and
for everyone), reactions, forward, paging and in-chat search, disappearing messages, pin, mute, archive, security
codes, honest delivery ticks.

## Layout

| Path | What |
|---|---|
| `api/SecuredEngine.kt` | The contract the UI uses (fixed). |
| `api/RelayConfig.kt`, `api/SecuredEngines.kt` | Config object and process-wide factory. |
| `chat/simplex/common/platform/Core.kt` | JNI declarations. Name, package and signatures must match the prebuilt `libapp-lib.so` exports (`Java_chat_simplex_common_platform_CoreKt_*`). Do not rename. |
| `internal/SimplexSecuredEngine.kt` | The engine: start-up, relay lock-down, commands, events, chat list cache. |
| `internal/ServerConfigPlanner.kt` | Pure logic that restricts the engine to our relays and verifies it. |
| `internal/LinkChecker.kt` | Offline link check against the allowlist. |
| `internal/CoreJson.kt`, `Commands.kt`, `StatusMapper.kt`, `ErrorMapper.kt` | Small JSON layer (org.json, tolerant of unknown fields), command strings, status and error mapping. |
| `internal/MessageMapper.kt` | Parsed items and chats -> `SecuredMessage` / `ChatSummary`; chat-list order. |
| `internal/InputRules.kt` | Input limits and checks: text and reply size, reaction set, search sanitising (G1), security codes, page windows. |
| `internal/ArchiveStore.kt` | The local-only archive flags (a small file in the no-backup folder). |
| `internal/DbKeyStore.kt` | Database passphrase, wrapped by an Android Keystore key; `replace()` for restores. |
| `backup/` | The 12-word backup (see "Backup with 12 words"). |
| `names/` | `@names`, route A (see "@names (route A)"). |
| `api/SecuredPlan.kt`, `api/SecuredPlans.kt`, `plan/` | The paid gate: the plan on this phone and what it unlocks (see "Paid gate"). |
| `api/SecuredWipe.kt`, `api/SecuredWipes.kt`, `wipe/` | "Erase Secured on this phone", the duress wipe (see "Wipe"). |
| `internal/NativeCore.kt` | Loads the native libraries once per process. |
| `internal/SecuredLog.kt` | The only logger. |

## How config is passed

The core never reads properties files. The app module builds the config and calls the factory:

```java
RelayConfig config = new RelayConfig(smpServers, xftpServers, allowedHosts); // List, List, Collection
SecuredEngine engine = SecuredEngines.create(applicationContext, config);    // process-wide singleton
engine.start();
```

- `smpServers` / `xftpServers`: full addresses `smp://<fingerprint>:<password>@host:port` (they contain relay
  passwords; `RelayConfig.toString()` prints counts only).
- `allowedHosts`: hosts a link may point at. Must contain every SMP host, otherwise our own invites are refused.
- `create` is cheap: nothing is loaded until `start()`. A bad config does not throw; `start()` goes to `FAILED`
  with a readable error.

## Threading model

- **Engine thread** (`encrogram-secured-engine`, single thread): every engine command
  (`chat_send_cmd_retry`), start-up, state changes and the chat list cache. Nothing races.
- **Receive thread** (`encrogram-secured-recv`): loops on `chat_recv_msg_wait` (2 s timeout) and hands each
  event to the engine thread.
- **Main thread**: every `SecuredCallback` and `SecuredListener` call is posted here.
- `chats()`, `state()`, `profile()` and `checkLink()` are cheap and callable from any thread.
- `addListener` immediately replays the current state (`onStateChanged`, plus `onError` when `FAILED`), so a
  screen attached late still learns why Secured is not running.
- Long network commands (creating an invite, connecting) hold the engine thread; other calls queue behind them.

## Start-up (every start, fail closed)

1. `System.loadLibrary("app-lib")` then `initHS()`, once per process, as upstream does. `pipeStdOutToSocket` is
   never called (it would capture Telegram's stdout too).
2. Passphrase from `DbKeyStore` (random 32 bytes, base64; AES-256-GCM wrapped by Keystore key
   `encrogram_secured_db_wrap`; stored in SharedPreferences `encrogram_secured_keys`; written with `commit()`
   before the database exists). Databases: `noBackupFilesDir/encrogram-secured/secured_{chat,agent}.db`.
3. `chatMigrateInit(prefix, key, "yesUp")`, `/set file paths {...}`, `/_files_encrypt on`, `/u`.
   If the file-path or file-encryption step fails, the store is closed and the next start redoes the whole open.
   No user -> `NEEDS_PROFILE` (nothing touches the network). `createProfile` first writes the marker
   `noBackupFilesDir/encrogram-secured/first_run_lockdown`, then sends `/_create user {...}`.
4. Relay lock-down, all through the engine thread, before `RUNNING`:
   - While the first-run marker exists, `/network socks=127.0.0.1:9 socks-mode=always …` (a closed local port)
     is set and verified first, so no connection can leave the phone while the new user still has preset servers;
   - otherwise `/network socks=off smp-proxy=unknown smp-proxy-fallback=no`, reply checked (`smpProxyMode=unknown`,
     `smpProxyFallback=prohibit`);
   - `/_operators` then `/_operators [<every operator with enabled:false>]`, reply checked;
   - `/_start main=on` (the engine only accepts server changes on a started chat);
   - `/_servers <userId>` then `/_servers <userId> [{"operator":null,"smpServers":[ours],"xftpServers":[ours],...}]`
     (stale custom entries deleted, ours updated in place or added);
   - `/_servers <userId>` read back and verified: no enabled operator, effective SMP and XFTP servers exactly ours,
     and no operator domain covering our hosts.
   - the preset "team" contact card is deleted (`/_delete @id full notify=off`, no network) and the chat list is
     loaded (`/_get chats <userId>`);
   - on a first run only: switch to the normal network settings above, verify them, then delete the marker.
   Any failure at any point after `/_start` (any exception, not only expected ones): `/_stop`, the first-run lock
   stays or is put back, state `FAILED`, readable error.

Link checks (`LinkChecker.check(link, allowedHosts, smpServers)`): queries with a raw `;`, an encoded or empty
parameter name, a repeated name or control characters are rejected, so the link can't be read two ways. Every
host in the link must be one of our SMP servers, with matching port (default 5223) and fingerprint when given.

Other commands: invite `/_connect <userId>` (the short `https://<our SMP host>/i#…` link is returned; the
invite is discarded if it fails our own link check), connect `/connect <checked link>`, read `/_read chat @<id>`.
Commands are made pure ASCII (non-ASCII escaped as `\uXXXX` in JSON) because the JNI glue passes Java's modified
UTF-8. Source of every shape: `research/simplex-chat-api-for-ui.md` §1, checked against the core source.

## v2 commands

| Contract call | Engine command | Reply |
|---|---|---|
| `createProfile` | `/_create user {"profile":{…,"preferences":{"fullDelete":{"allow":"yes"},"calls":{"allow":"no"}}},…}` | `activeUser` |
| `updateProfile` | `/u`, then `/_profile <userId> {whole Profile}` (read-modify-write) | `userProfileUpdated` / `userProfileNoChange` |
| `messages(chatId, page)` | `/_get chat @<id> [before=\|after=\|around=<itemId>] count=<n> [search=<text>]` | `apiChat` |
| `sendMessage` | `/_send @<id> json [{"msgContent":{"type":"text","text":…},"quotedItemId":<id>?,"mentions":{}}]` | `newChatItems` |
| `itemAction(Edit)` | `/_update item @<id> <itemId> live=off json {"msgContent":{…},"mentions":{}}` | `chatItemUpdated` / `chatItemNotChanged` |
| `itemAction(DeleteForMe)` | `/_delete item @<id> <id1>,<id2> internal` | `chatItemsDeleted` |
| `itemAction(DeleteForEveryone)` | `/_delete item @<id> <ids> broadcast` | `chatItemsDeleted` |
| `itemAction(React)` | `/_reaction @<id> <itemId> on\|off {"type":"emoji","emoji":…}` | `chatItemReaction` |
| `itemAction(ForwardTo)` | `/_forward @<to> @<from> <ids> ttl=default` | `newChatItems` (target chat) |
| `chatAction(SetPinned / SetMuted)` | `/_get chat @<id> count=1` (current settings), then `/_settings @<id> {whole ChatSettings}` | `cmdOk` |
| `chatAction(SetArchived)` | none: local only | - |
| `chatAction(ClearHistory)` | `/_clear chat @<id>` (local) | `chatCleared` |
| `chatAction(Delete)` | `/_delete @<id> full notify=on\|off` | `contactDeleted` |
| `chatAction(SetDisappearing)` | `/_set prefs @<id> {whole userPreferences, timedMessages {allow:yes, ttl?}}` | `contactPrefsUpdated` |
| `securityCode` | `/_get code @<id>` | `contactCode` |
| `verifyContact` | `/_verify code @<id> [<digits and spaces>]` | `connectionVerified` |
| `connect` (before connecting) | `/_connect plan <userId> <expanded link>`; `ownLink` → `OWN_LINK`, nothing connected | `connectionPlan` |
| Saved Messages (`chatId` -1) | same commands with `*<noteFolderId>`: `/_get chat *…`, `/_create *<id> json [...]` (not `/_send`), `/_update item *…`, `/_delete item *… internal`, `/_forward` either way, `/_clear chat *…` (only for `ClearHistory`) | as above |

### Saved Messages, own invites, short links (8 November 2026)

- **Saved Messages** is SimpleX's local note folder (`ChatInfo` type `local`), shown as chat id `SAVED_MESSAGES_CHAT_ID` (-1). Local only: nothing is sent to a relay, items never notify. Refused with NOT_ALLOWED: reactions, replies, mute, archive, disappearing, verify, pin (the core can't set `favorite` on a note folder) and `ChatAction.Delete` (a list "delete chats" must never wipe notes; only `ClearHistory` clears them).
- **Own invite:** `/connect` would silently connect you to yourself (`connectionPlanProceed` is true for `ownLink`), so `connect` asks for the plan first.
- **Short links:** `createInvite` strips `?p=<port>&c=<keyHash>` when they name exactly one of our approved relays (`LinkChecker.compact`, only if `expand` restores the identical string); `checkLink` and `connect` re-add them (`LinkChecker.expand`) before validating. Without the query the core would have no key hash for the relay. Links for other hosts are untouched.
- **Reactions:** `/_get chat around=<id>` returns the item itself without reactions (`Store/Messages.hs` `getDirectChatAround'`), so the engine doesn't pre-check own reactions; it maps the core's fixed answers (`reaction already added/removed` → ok, `too many reactions` → the limit message). Only those three strings become error tags.

`sendText` is `sendMessage(…, null, …)`; `messages(chatId, limit)` is `messages(chatId, MessagePage(limit))`.
Every action result also arrives through the listener; callbacks only say whether the action was accepted.

### Behaviour

- **Pin** is SimpleX's `favorite`, **mute** is `enableNtfs` (`none` / `all`). `/_settings` replaces the whole
  ChatSettings, so the current one is read first and only one field changes (`sendRcpts` and future fields stay).
- **Archive** is local only: a set of contact ids in `noBackupFilesDir/encrogram-secured/archived_chats`, never
  sent. Not SharedPreferences: those can be backed up (Telegram's manifest allows backup) and a restored list would
  mark the wrong chats, because contact ids start again on a new device. Ids of chats that are gone are dropped at
  every list reload.
- **Order:** `chats()` is pinned first, then newest activity, then id.
- **Profile preferences:** new profiles get `fullDelete: yes` and `calls: no` in `/_create user`. At every start,
  after the relay lock-down is verified, a profile without them gets one read-modify-write `/_profile` that keeps
  every other field (the core replaces the whole profile, gotcha G4). It is a no-op once merged and never fails the
  start. `updateProfile` uses the same merge.
- **Delete:** for me = `internal` (row removed, `onMessagesRemoved`). For everyone = `broadcast`: the core removes
  the row when `fullDelete` is on for us (`onMessagesRemoved`) or only marks it (`onMessageChanged` with
  `deleted=true`). A deleted message never carries text, a quote or reactions, even though the core keeps them in a
  marked item's JSON. A deleted last message shows no text in the chat list.
- **React:** only `SECURED_REACTIONS` (heart = U+2764 alone), else `NOT_ALLOWED` before anything is sent. Adding a
  reaction we already have, or removing one we don't, is a no-op; a fourth own reaction is `NOT_ALLOWED`.
- **Edit:** the message is read first; only our own text message with `meta.editable` (under 24 h, not forwarded,
  sent) can be edited, else `NOT_ALLOWED`. The core's `invalidChatItemUpdate` maps to `NOT_ALLOWED` as well.
- **Reply size:** the core copies the whole quoted text into the reply (`/_send` has no way to shorten it), so a
  reply is refused when new text + quoted text + 300 bytes of quote overhead exceeds the 13,000-byte text cap.
  `QuotePreview.text` is cut to 300 characters for the UI.
- **Search (G1):** `search=` is plain text, and JNI's modified UTF-8 mangles characters outside the BMP. Such
  characters and control characters split the query and the longest remaining run is searched (a wider match,
  never a missed one). An emoji-only query is `NOT_ALLOWED`. Queries are capped at 256 characters.
- **Disappearing messages:** `SetDisappearing(ttl)` sets OUR timer for the contact (`allow: yes, ttl`); `null`
  keeps `allow: yes` without a timer, so the contact can still use theirs. `ChatSummary.disappearingTtlSeconds` is
  our timer when the feature is on for both sides. Marking a chat read starts the countdown of received timed
  messages; the engine then reports them with `onMessageChanged` (`expiresAtMs` set).
- **Security code:** `securityCode` returns the core's code (digit groups). `verifyContact(code)` accepts digits and
  spaces only; `null` clears verification. Both reload the list so `verified` follows the core.
- **Network (8 November 2026):** `NetworkWatch` follows the default network (ConnectivityManager callback) from
  opening the store until `stop()` and sends each real change as `/_network info {"networkType":"wifi","online":true}`,
  as the official app does. The core hears `online:false` only when the phone has no network at all for 3 s (never
  from Android's "validated" check, which can be blocked on a working network), so it retries at once when the
  network is back. On every switch to another network, or a network coming back, the engine sends `/reconnect` once
  the network has been stable for 2 s: a relay connection opened on the old network can go silent without an error,
  and the agent would keep it (and every send and subscription on it) for 15+ minutes. `isOnline()` (screens only) is
  false without internet or behind a captive portal. No ConnectivityManager, no permission or no callback: online.
  `TELL_CORE_OFFLINE = false` turns the offline report off (the reconnect stays).
- **Link joins:** one row, `JOINED_BY_LINK`. The link owner's `invitedViaGroupLink` item is hidden and remembered
  (group and member id in `noBackupFilesDir/encrogram-secured/link_joins`, pruned with the groups); that member's
  `memberConnected` row becomes the one row. The member record never decides it (contact deletes and merges change
  it). The joiner's own row is `JOINED_BY_LINK` with no name when the GroupInfo has `viaGroupLinkUri`/`preparedGroup`.
  Other members can't tell a link join from an invitation (no marker in `x.grp.mem.new`): they keep "invited" then
  "joined".
- **Row preview:** `/_get chats` gives one newest item per chat; when that is a row we skip (members connecting
  after our join, feature or profile changes), the list reload looks back up to 3 × 50 items for the newest message
  or shown service row (`lastMessageText` or `lastEvent`). Cached per chat while its newest item stays the same (new
  skipped rows move the key along), and event-driven reloads run at most once per 500 ms.
- **Gone:** `ChatSummary.gone` is true when our membership is over (left, removed, rejected, deleted).

### Events handled

| Event | Listener |
|---|---|
| `newChatItems` | `onMessageReceived` (incoming), row update |
| `chatItemsStatusesUpdated` | `onMessageStatusChanged`, last-message ticks in the row |
| `chatItemUpdated` (contact's edit) | `onMessageChanged`; list reload when it is the row's last message |
| `chatItemReaction` | `onMessageChanged` with the full reaction list |
| `chatItemsDeleted` (contact's delete, or `timed:true` expiry) | `onMessagesRemoved` (row gone) or `onMessageChanged` (marked) |
| contact and chat-info events (`CHAT_LIST_EVENTS`) | list reload, `onChatsChanged` |

Replies to our own actions are applied the same way (the core does not echo them as events). Forwarded copies
arrive with `onMessageReceived` in the target chat.

Status mapping: `sndNew`/`sndWarning` -> SENDING, `sndSent` -> SENT_TO_SERVER, `sndRcvd` -> DELIVERED,
`sndError*` -> FAILED, `rcvNew`/`rcvRead` -> RECEIVED. Unknown states never claim progress.

Errors: `NOT_ALLOWED` is a refusal by the protocol's or our rules (edit after 24 h, delete for everyone too late,
unknown reaction, reaction limit, reply to a deleted message, emoji-only search, nothing forwardable). Malformed
input (empty, too long, bad page) is `UNKNOWN`, as before.

## Background receiving

Package `app.encrogram.core.background`. No Telegram imports; the app passes the small icon, accent colour and the tap intent through `NotificationConfig` (`SecuredBackground.install`).
- **What runs:** `SecuredService`, a foreground service of type `remoteMessaging`, keeps the process alive so the engine's relay connections stay open. It starts the engine (idempotent), never stops it, and turns incoming messages (not outgoing, not from muted chats, not the chat on screen) into notifications. `SecuredBootReceiver` restarts it after boot or an update, only if the flag file `noBackupFilesDir/encrogram-secured/background_on` exists (outside Android backups, so a restored phone never starts it by itself). Tap intents carry a random per-install token (`open_token` in the same folder); `SecuredHooks` ignores `OPEN_CHAT` intents without it, because `LaunchActivity` is exported. There is no swipe-from-Recents restart: Android refuses background service starts from an alarm, so the service relies on `START_STICKY`. `BatteryHelper` has the battery-exemption checks and request intent.
- **Channels:** group `encrogram_secured`; `encrogram_secured_messages` (high) and `encrogram_secured_service` (low, no badge). Posted with tag `encrogram_secured` and one fixed id (`NotificationText.MESSAGES_ID`), so Telegram's untagged ids cannot touch it.
- **What a notification shows:** one combined notification for all Secured chats (owner, 8 November 2026), hidden mode only. Title "Secured", text "1 new message", "5 new messages" or "5 new messages in 3 chats"; no sender, no text, no actions; the lock screen shows "New Secured message" without counts. A tap opens the chat when everything unseen is from one chat, otherwise the list. Opening the list clears it; opening a chat takes that chat out of the count. Counts live in memory (`UnreadTracker`), so a restart can only undercount.
- **Contact requests (D12):** a request the last list didn't have joins the same notification ("New contact request", or "…, 1 contact request" after the message count; lock screen "New Secured contact request"). The engine announces it once through `SecuredListener.onContactRequestReceived`; an accepted or rejected request drops out on `onContactRequestsChanged`; a tap opens the list. These request texts are placeholders in the OWNER WORDING block of `NotificationText`, waiting for the owner's wording.
- **Known limits:** force-stop stops it until the app is opened again. No reply or mark-read actions yet. Prompt delivery while the phone is idle (Doze) needs the battery exemption. After the user swipes the app away, the restart alarm may be refused by Android 12+ and then the service returns only at the next app launch or boot. Battery cost is not measured yet.

## Backup with 12 words

Package `app.encrogram.core.backup` plus the backup section of `SimplexSecuredEngine`. Design: `docs/recovery-phrase-plan.md` (including the Fable review). No new dependency.

| File | What |
|---|---|
| `Bip39.kt` | 12 English words <-> 16 bytes of entropy with the 4-bit checksum; NFKD/lower-case input; suggestions. Word list: `src/main/resources/app/encrogram/core/backup/bip39-english.txt` (official `bip-0039/english.txt`, MIT notice next to it), SHA-256 checked on load. |
| `Kdf.kt` | BIP39 seed (platform `PBKDF2WithHmacSHA512` for ASCII, hand-written PBKDF2 otherwise); HKDF-SHA256 by hand; `backupId = hex(HKDF(seed, info "encrogram/backup/id/v1", 32))`, `backupKey = HKDF(seed, "encrogram/backup/key/v1", 32)`, salt none. A storage format: iOS must match (known answers in `KdfTest`). |
| `Envelope.kt` | `"ENCB" \| 0x01 \| nonce(12) \| AES-256-GCM(key, createdAt u64 \| counter u64 \| dbKeyLen u16 \| dbKey \| zip, aad "ENCB"\|0x01)`, 20 MiB cap, rollback check. |
| `BackupClient.kt` | `PUT/GET/HEAD/DELETE <base><id>` with `HttpsURLConnection` only; HTTPS, no redirects or caches, 15 s connect / 60 s read (HEAD 15 s), bodies capped, 404 = no backup. GET and HEAD return the server's `ETag`; `tagDecision` is the check before an upload (same tag or 404: upload; different tag: another phone; no answer: don't pause the chat). |
| `KeyVault.kt` | `backup/keys.bin`: id + key under AES-GCM Keystore key `encrogram_secured_backup_ids` (no user auth). `backup/phrase.bin`: entropy under RSA-OAEP key pair `encrogram_secured_backup_phrase` (user auth, 30 s, unlocked device on API 28+, StrongBox with fallback; encrypting needs only the public key). `metaBox()`: AES-GCM key `encrogram_secured_backup_meta` (no user auth) for BackupStore's sealed files; "turn off" keeps it. |
| `BackupStore.kt` | `backup/state` (counter, last backup, changed flag, error code, upload owed, skip-check-once, paused for another phone, failures in a row, last attempt, newest counter seen per backup id hash), `backup/restore_pending` (contacts to repair with their flags, and the item id the restore started from), and two sealed files: `server_tag.bin` (ETag of this phone's last upload, bound to the id) and `delete_queue.bin` (ids whose server copy must still be deleted). Pure rules: `backoffMs`, `autoDueMs`, `autoPaused`. |
| `RestoreRepair.kt` | Pure rules per restored contact: sync, forced sync (once), switch, wait, done or drop; what counts as proof; the restore's commit order. |

All files under `noBackupFilesDir/encrogram-secured/backup/`. Config: `RelayConfig.backupBaseUrl` (app: `SECURED_BACKUP_BASE_URL` in `encrogram/secured.properties`); null or not `https://.../` means backup calls fail with NOT_ALLOWED.

- **Threads:** network and sealing on `encrogram-secured-backup`; Keystore and words (`newPhrase`, `showPhrase`, `enableBackup`'s storing) on `encrogram-secured-phrase`, so "Show 12 words" never waits behind a 20 MB upload; export, import and the repair on the engine thread.
- **One upload** (one at a time; "Back up now" during another waits for it): HEAD the server copy while the chat still runs (no answer: no pause, retry later) -> for automatic uploads compare the ETag with this phone's last one (different: `otherPhone`, automatic uploads paused until "Back up now") -> engine thread: `/_stop` -> wait 0.5 s -> `/set file paths` with empty files and assets folders (text only) -> `/_db export` -> folders back -> `/network` checked -> `/_start` -> backup thread: seal, PUT, HEAD for the new ETag (kept sealed). Any failure to resume closes the store and goes to FAILED.
- **Triggers:** `enableBackup` and `backupNow` (both skip the tag check); owed uploads: right after a restore (skips the tag check once), 10 s after `contactConnected`, 30 s after a finished queue switch (`contactSwitch` `rcv`/`snd` `completed`) or a completed repair sync, coalesced (each request in a burst pushes the timer, at most 5 min after the first); and once a day when something changed. Failed automatic uploads back off 30 min, 1 h, 2 h ... 24 h (reset on success); `too_large` is never retried automatically.
- **Turn off:** the id is queued (sealed) before the DELETE; words and keys on the phone go either way. A failed delete is retried at each start and after each upload attempt; the result then says the server copy is still there. A phrase change queues the old id the same way.
- **Restore** (only in NEEDS_PROFILE; the phone needs a screen lock): download (keeps the ETag), open, counter check -> zip in `tmp/` -> `/_db import` -> close -> `DbKeyStore.replace(backup key)` -> `chatMigrateInit` -> `/_db encryption` to a fresh key -> `replace(fresh)` -> delete `.bak`/`.exported` -> reopen -> contact list -> repair list saved -> words, keys and ETag stored -> `restore_in_progress` marker cleared (commit point: any failure before it, including a marker that won't delete, fails the restore and wipes; a crash before it is wiped at the next start) -> first-run network lock -> normal start -> the owed upload.
- **After a restore, per contact:** once, `/_sync @id force=on` when the stats say `ok` and `ratchetSyncSupported`; plain `/_sync @id` when the core reports `allowed`/`required`. Proof that the ratchet works both ways is only a completed sync (`ok` after `started`/`agreed`) or a delivery receipt on one of our messages sent after the restore; a decrypted incoming message is not. Then `/_switch @id` once the contact is ready and no switch is running; the contact leaves the list when the switch is over. Any contact whose sync state becomes `required` is re-synced automatically (at most every 10 min, never forced). Groups: see the `G1:` note in `restoreOnEngine`.
- **Logs:** fixed event names only (`BACKUP_*`, `RESTORE_*`, `RATCHET_SYNC`, `QUEUE_SWITCH`), HTTP status as the count. Never words, id, key, URL, ETag, database key or archive.
- **Not verified without a device:** Keystore behaviour (auth window, StrongBox RSA-OAEP, invalidation), real export/import/re-key with the prebuilt core, nginx answers.

## Product v1 (28 November 2026)

Fork branch `encrogram/v1`. New in `internal/`:

- `FormattedTextParser`: the core's `formattedText` into the contract's `FormattedText` (bold, italic, strike, code,
  secret, links with their real target). `FormattedText.textWithSecretsHidden()` masks secret runs for previews,
  quotes and the reply strip. `CoreQuote.shownText` is the display text; `text` stays raw for `GroupRules`.
- `SafetyJson`, `ReportRows`: hide a member for me (`/_member settings`), block for everyone (`/_block ... blocked=on`),
  report to the group's moderators (`/_report ... reason=`), and the report and blocked-sender rows.
- `AddressJson`: the personal link (`/_address`, `/_show_address`, `/_delete_address`, `/_address_settings`) and contact
  requests (`/_accept incognito=off`, `/_reject ... notify=off`). Auto-accept is always turned off: a link that comes
  back with it on is fixed before it is shown.
- `Retention`: Keep messages through the core's chat item TTL (`/_ttl <user> <seconds>`, 0 = forever, at most 3650 days).
- `SecuredDelete`: "Delete Secured profile" in order: the personal link on our relay (`DeleteLinkStep`; not proven gone:
  `LINK_NOT_CONFIRMED`, nothing else deleted, unless the user chose "Delete anyway", `linkMayStay`), old copies, this
  phone's server backup copy, backup off, reset. What stayed is said in two slots, the link's and the backup copies'.
- Backup size: `BackupStore.Meta.sizeBytes`, and `BackupState.sizeBytes`, `limitBytes`, `tooLarge` (limit
  `BACKUP_LIMIT_BYTES`, 20 MB).

983 JVM tests at `edcd5b86` (`FormattedTextParserTest`, `SafetyEngineTest`, `MyLinkEngineTest`, `MyLinkDeleteEngineTest`,
`RetentionTest`, `RetentionEngineTest`, `SecuredDeleteTest`, among others).

Delete order after the reviews of 28 November: the personal link, then older copies a past "turn off backup" queued, then
this phone's copy, backup off, reset. Any step that fails stops it before anything on the phone goes.

Delete's link step is one decision table, `DeleteLinkStep` (its class comment has the rows; `DeleteLinkStepTest` tests
each). Inputs: the engine (running, no profile, or a profile that can't be read) and the link on this phone, read in one
engine-thread hop; the remembered delete (`PendingLinkDelete`, one line), judged against the current config each time it
is read; online; `/_server test` on our relays; our relay's answers. Outcomes: `NONE`, `DELETED` (our relay answered
AUTH to `/_connect plan`), `NOT_CONFIRMED`. Every delete is remembered before it is sent, a link that can't be asked
about too, and forgotten only once proven gone. A remembered link is asked about first; a live one after the core's
queue-deletion events (no proof by themselves: they name no address). Only links on our current relays are ever asked
about. A profile that can't be read, a memory that can't be read or a link that can't be asked about is `NOT_CONFIRMED`,
never `NONE`. The finished "Delete anyway" says `ErrorMapper.MY_LINK_STAYED` (ENGINE), or a backup copy's note followed
by `MY_LINK_ALSO_STAYED`.
A quote of a blocked member carries no text (`CoreQuote.blockedSender`), and edit history hides secret runs.

## @names (route A)

A name is a public record on our own web host that points at someone's personal link on our relay. The app shows
`@label`; the full name `label.<suffix>` exists only on the wire. Plan: `research/names.md` section 3; what the host
serves: infra runbook 14.4. Contract: `api/SecuredNames.kt` (`SecuredNames`, `NameLookup`, `MyName`) and the
`@names` block of `SecuredEngine`. Package `app.encrogram.core.names`:

| File | What |
|---|---|
| `NamesHost.kt` | The seam: `NamesHost` (one GET) and `NamesWiring` (the host and the lookup thread; engine tests pass a fake host). |
| `HttpsNamesHost.kt` | `GET <base><label>.<suffix>.json` with `HttpsURLConnection` only: HTTPS, no redirects followed, no caches, 10 s connect and read. |
| `NamesClient.kt` | Status and body: 200 is a record (`name` and `simplexContact[0]`; strict UTF-8 JSON, 16 KB cap), 404 not found, 429 busy, anything else (3xx included) a server error, no answer network. Builds the path only from an exact label and a DNS-name suffix. |
| `NameRules.kt` | Pure: names on only with a valid base (the backup address rules) and suffix; a record is usable only with exactly `label.<suffix>` as its `name` and a short contact link (`/a#`, https or `simplex:`) that `checkLink` approves, with a whole key; the `MyName` steps. |
| `NameResolver.kt` | The one step both `lookUpName` and `myName` use: GET, then the rules. |
| `RequestedNameStore.kt` | The label this phone asked for and whether its record was ever seen pointing at this phone's link (a second line, `active`, written in the same rename): `noBackupFilesDir/encrogram-secured/requested_name`, deleted by "Reset Secured" and "Delete Secured profile". |

`LinkChecker.isShortContactLink` and `LinkChecker.sameShortLink` (same kind, key and host set, so the https and
`simplex:` forms of one link match) are the link pieces.

- **Config:** `RelayConfig.namesBaseUrl` and `namesSuffix` (app: `SECURED_NAMES_BASE_URL`, `SECURED_NAMES_SUFFIX` in
  `encrogram/secured.properties`, both owner decisions). Either one empty or invalid: names are off (`namesEnabled()`
  false, `NOT_ALLOWED`).
- **Threads:** lookups run on their own thread (`encrogram-secured-names`, created at the first lookup), never on the
  engine, network or backup thread. `lookUpName` needs no chat core and works in any engine state. `myName` reads the
  personal link (`/_show_address`, local) and the label on the engine thread, and needs the engine running. Answers are
  posted to the main thread.
- **`myName`:** `Off` (from the config alone) -> `NoLink` -> `None` -> GET, then the table in `NameRules`: the same link
  `Active` (and the label marked seen active); not found `Requested` while never seen active, `None` with the label
  forgotten once it was (an approved name the owner removed); another link, or a record the rules refuse, `Elsewhere`.
  Only the last four contact the host. The label change is written on the engine thread, only while the engine runs and
  the label is still the one looked up.
- **Errors:** not a label, or a record that breaks the rules (wrong name, not a contact link, another relay, cut-off key,
  over 16 KB, not a record): `INVALID_LINK`; no answer, 429 or a server error: `NETWORK`; names off: `NOT_ALLOWED`. In
  `myName` a record the rules refuse (`NameRules.check`) is `Elsewhere` instead; over 16 KB or not a record stays an error.
- **Logs:** `NAMES` with fixed words (`lookup_found`, `lookup_free`, `lookup_fail_<kind>`, `my_name_<state>`,
  `requested_set`, `requested_forgotten`, `requested_seen_active`, `requested_removed`), HTTP status as the count. Never a
  label, name, link or record.
- **Tests:** `NamesClientTest`, `NameRulesTest`, `RequestedNameStoreTest`, `SameShortLinkTest`, `NamesEngineTest` (fake
  host through the harness).
- **Not verified:** the real HTTPS path against our host (14.4 isn't deployed), and on a device.

## Paid gate (6 December 2026)

Secured needs a plan in a build that sets `SECURED_PLAN_BASE_URL`. With no address at all the plan is "not required"
and nothing below runs. An address that is set but unusable (not `https://host/.../`, user info, spaces, a host the
URI parser rejects), or keys of which none parses as a P-256 public key, give `MisconfiguredPlan`: required, always
`NO_PLAN`, no grant, every server call answers "This version of Encrogram can't check plan codes. Update the app."
A typo in the build must lock, never open, because naming an address already took the passwords out of the relay
addresses. Wire format: `docs/plan-protocol.md`. Decisions: `research/monetization.md` §11-13.

Two contracts in `api/SecuredPlan.kt`, one object behind both (`plan/PlanService`):

- `SecuredPlan`, for the screens: `status()`, `activate(code)`, `refresh()`, guest passes, `removeFromThisPhone()`.
- `RelayAccess`, for the engine: `grant()` is the two relay passwords and the limits, or null while locked. The relay
  addresses stay in the build; only the passwords come from the plan, so a plan can never point the app at another relay.

The engine's plan refusals are two states with two error kinds (sentences in `ErrorMapper`):

| State | Kind | Examples | UI |
|---|---|---|---|
| Secured is locked (`EngineState.NEEDS_PLAN`) | `NEEDS_PLAN` | any relay call (`needsPlan`), a chat's messages (`lockedRead`), Delete with a link (`deleteLocked`) | "Enter code" |
| The plan works but doesn't include this (`PlanLimitRules`) | `PLAN_LIMIT` | a guest pass sending a file or creating a group, a file or group above the plan's size, an `@name` | the message as it is |

Every engine call gated as `EngineGate`'s `Needs.RELAY` (sends, connects, every change the core takes to a relay, and
mark-read) first asks `grant()`: the plan's timer doesn't count deep sleep, so after a sleep past the end the first send
locks the engine and is refused as locked instead of reaching a relay with the old password. Reads don't ask.

The plan's state is never stored. It is one pure function of the stored record and trusted time (`PlanMachine.decide`):

| Condition | State | Engine may use our relays |
|---|---|---|
| no activation address in the build | `NOT_REQUIRED` | yes, as before |
| an address or keys the build can't use (`MisconfiguredPlan`) | `NO_PLAN` | no, for good |
| no record, a record for another device token, or a stored grant that no longer verifies | `NO_PLAN` | no |
| the server answered `ended` | `EXPIRED` | no |
| now < end | `ACTIVE` | yes |
| end <= now <= end + grace | `GRACE` | yes |
| now > end + grace | `EXPIRED` | no |

| File | What |
|---|---|
| `PlanMachine.kt` | The table above, and the phone's own two limit rules (no file password means no sending files; the product's file cap). |
| `PlanClock.kt` | Trusted time as a mark: (trusted time, `elapsedRealtime` when taken). See "Clock rule" below. |
| `GrantVerifier.kt`, `Grant.kt` | The checks of protocol §4, in order: known key and ECDSA P-256 signature (the platform's `Signature`), version, kind, device, times, password characters. |
| `PlanClient.kt`, `HttpsPlanHost.kt`, `PlanHost.kt`, `PlanDeadline.kt` | The three POST calls. HTTPS only, no redirects, no cache, body and answer caps, 30 s for a whole request (a cut one is no answer), a fixed `User-Agent: Encrogram`. |
| `PlanAnswers.kt` | Protocol §5 as one table: for each call and each refusal, what happens to the stored plan and what the user is told. |
| `PlanStore.kt`, `PlanKeystoreBox.kt`, `PlanRecord.kt` | The record, sealed with its own Android Keystore key in `noBackupFilesDir/encrogram_plan/` (synced to disk before it replaces the old file; a key is made only after the read retries found none). That folder is outside the one Reset and Delete wipe: a plan outlives a Secured profile. |
| `PlanService.kt` | One writer thread, what is held as one named state (`Held`), immutable snapshots for readers, one timer for the next change and the next ask, listeners on the main thread. |
| `MisconfiguredPlan.kt` | The locked plan of a build whose address or keys can't be used. |
| `PlanMessages.kt` | Every sentence the module shows. |
| `PlanLog.kt` | Fixed words only: never a code, a token, a password or a server answer. |

Rules that must not drift:

- **A failed call never locks.** Only our server's own refusal, or the end time inside a signed grant, locks Secured.
- **Nothing changes on a bad answer.** A grant that fails a check, a grant signed before the one already held (an old
  answer played again), and a live grant that this phone's clock reads as already over (the phone's date is ahead) all
  count as no answer. The last one tells the user to fix the date.
- **One place per phone.** The device token is 32 random bytes made on the phone for one code. A retry after a lost
  answer sends the same token. Entering another code frees the old code's place, best effort.
- **What the server learns** is the code, that token and the caller's IP address. Never the profile, a contact, a link
  or anything from Telegram.
- **Clock rule.** Trusted time keeps running on `elapsedRealtime`, so setting the date back stops nothing. A step from
  the last mark adds the elapsed time since it (after a phone restart, at least the time since boot), and is never
  below the wall clock or the mark itself. A stored mark only moves time forward when read. Only a newly verified
  grant moves it back, to `max(iat, wall clock)`. The mark is written into the record (`clock`, `clockElapsed`) with
  every grant, at once when the plan's state changes by time (`ACTIVE` to `GRACE` to `EXPIRED`), and again once trusted
  time is 5 minutes past the last write: by the plan's timer (at least hourly), or, because that timer doesn't count deep
  sleep, at the first read of the plan after those 5 minutes (a screen, or the engine at each event, reconnect and relay
  call). A write that fails is tried again by the next evaluate, at most once a step from reads. So a restart of the
  phone loses the time since the last write: at most about 5 minutes while the app runs and something reads the plan,
  longer when nothing does (deep sleep with no reads) or the app isn't running at all; plus the time the phone was off.
  An end a read or the timer has seen is written at once, so a restart with the date set back can't undo it.
- **Refresh rule.** One timer waits for the first of: the next change by time, or the next ask that is both wanted and
  allowed, and never more than an hour. An ask is wanted when the grant is `refreshMs` old or the plan is `EXPIRED`
  (`PlanMachine.refreshWanted`), or when the stored grant is stale. It is allowed 15 minutes after the last ask (the
  user's or automatic), measured on `elapsedRealtime`. The app's start (`refreshIfDue`) uses the same rule. So a
  process the background service keeps alive still picks up a renewal, a revocation or a password change, and an ask
  that keeps failing can't spin.
- **Renewal rule (F10).** When the relay passwords are changed on our servers (runbook §16.5), a phone keeps the old
  ones until its next refresh, and every create (invite, group link, personal link, upload) is refused. So when our
  relay answers SMP `AUTH`, and the passwords come from the plan, what follows depends on what `AUTH` can mean for that
  call (`AuthCause`, given at the call site; the table is `SimplexSecuredEngine.accessRefused`):
  - `OUR_PASSWORD`: the call only creates on our relay (an invite, a group link, My link). The engine asks the plan
    again and the user reads "Secured is renewing its access to Encrogram's servers. Try again in a moment." (kind `NETWORK`).
  - `EITHER`: the call creates our queue and also reaches the other side's (connect, accept a request, join a group),
    so `AUTH` may also mean a used link or a deleted invitation. The engine asks the plan again quietly; the user reads
    the call's own error, as before.
  - `OTHER_SIDE` (the default): the call creates nothing on our relay (send, delete, leave, verify, reading a link),
    so `AUTH` means the other side is gone. Nothing is asked; the call's own error, as before.

  An upload that ends with the file error `auth` (XFTP `AUTH`, `FileStatusMapper.uploadAccessRefused`) asks quietly too;
  the failed upload keeps its failed state and can be sent again. Every ask is `RelayAccess.renew`, at most once per
  10 minutes (`internal/AccessRenewal`), the same call as "Check again"; new passwords reach the engine through its
  listener and are set again (`PlanLock` REAPPLY). Nothing is retried by itself. A build with no plan gate is unchanged.
- **Stale rule.** A stored record that reads exactly but whose grant no longer verifies (for example signed by a key
  a later build dropped) is kept, not deleted. The phone is `NO_PLAN` but keeps the code and token. It asks again with
  that pair through the refresh column of `PlanAnswers`: a new grant unlocks, `unknown_code`, `revoked` or
  `unknown_device` delete the file, and no answer keeps it. Typing the same code sends the same token.
  `removeFromThisPhone` deletes it and frees the place. A file that isn't our record at all is still removed.
- **A file the Keystore can't open just now** is read again after 5, 30 and 120 s. A code typed meanwhile is refused
  ("Encrogram couldn't read the plan saved on this phone just now. Try again in a moment."), because the saved token
  is out of reach. Once those reads are used up, a typed code goes ahead.

Known limits: a token made for a code that no answer has settled yet lives only in memory (a process death before the
first answer can use a second place; the server's swap rule covers it). The first `status()` after process start waits
for the load (not for the write after it), at most 2.5 s, which is why the app builds the plan first in
`Application.onCreate`; when that wait runs out, every later read answers "no plan" at once until the load ends and
announces itself. Time while the phone
is off is not counted, nor the time between the mark's last write and the restart: after a restart only the time since
boot is added to the stored mark, unless the wall clock is later. A removed or revoked plan locks at once. Its file is
deleted, or, when it can't be, emptied in place; a later start reads an empty file as no plan (without the Keystore)
and deletes it. Only a file that can be neither deleted nor emptied (in practice a read-only file system) is left as it
was: every evaluate tries again (the timer's at least hourly), and a restart of the app before one succeeds reads the
removed plan back. In that same state, a new code whose record can't be written either works from memory only, so such
a restart also reads the old plan; once writing works again, the next evaluate writes the new record over it. (When a
new code's record can't be written but the old file can be removed, a removed plan's file or the previous code's
record is removed instead, so a restart finds no plan rather than the old one. A file the Keystore couldn't open is
left alone: it may be this phone's own plan.) An `EXPIRED` phone whose process stays alive asks the server every 15 minutes (at most 96 small requests a day)
until it is renewed or removed; an `ended` answer after the first writes and announces nothing.

## Wipe (7 December 2026)

"Erase Secured on this phone": what the duress code runs and what "Forgot passcode" offers. Secured only. Design:
`research/locks-and-duress.md` §3.4. Contract: `api/SecuredWipe.kt`. It is not "Reset Secured" (which keeps the plan) and
not "Delete Secured profile" (which tells our relays). Two reaches (`WipeReach`): THIS_PHONE ("Forgot passcode", the
unreadable-lock page and every retry: the 12 words still restore) and EVERYTHING (the duress code, from every door: also
the 12-word backup on our server; see "Erase everything" below). The phone's part is the same for both, local and
offline.

**The one table** of what Secured keeps on this phone is `wipe/WipeTargets.kt` (`WipeTargetsTest` pins each entry to
the constant its store uses): the folders `encrogram-secured`, `encrogram_plan` and `encrogram_lock` under
`noBackupFilesDir`; the Keystore aliases `encrogram_secured_db_wrap`, `…_backup_ids`, `…_backup_phrase`, `…_backup_meta`,
`encrogram_secured_plan` and `encrogram_secured_lock`; the preferences `encrogram_secured_keys` and the names the app
passes to `SecuredWipes.install` (`encrogram_secured_ui`; a name not starting `encrogram_` is refused). A store that
adds anything on disk adds it there.

**Order** (`wipe/WipeMachine.kt`, one state per step: IDLE, MARKED, KEYS_GONE, QUIET, FILES_GONE, REOPENED, then IDLE
or UNFINISHED). Steps 1 and 2 run on the caller's thread before `wipe` returns, so the duress code's WIPED never comes
before the marker; the rest runs on the wipe's own thread `encrogram-wipe`:

1. `WipeLatch` closes and its generation moves on: from now on no store writes a Secured file or makes a Keystore key
   (`DbKeyStore`, `KeyVault`, `BackupStore`, `PlanStore`, `PlanKeystoreBox`, `LockStore`, `LockKeystoreBox`, the plan's
   timers and clock mark, the background flag and tap token); `SecuredService` doesn't start, and stops at the engine's
   next state call (the engine's stop counts the wipe first).
2. The marker `noBackupFilesDir/encrogram-wipe.pending` (a version byte and the reach: THIS_PHONE or EVERYTHING) is
   written through a synced temp file, renamed, and its folder synced. With EVERYTHING, then the note of what is owed on
   our server (below), on the same thread, before any key goes.
3. The screens hear `onWipeStarted`.
4. Every key is destroyed, and `encrogram_secured_keys` cleared and deleted: what a later step can't delete can't be read.
5. Each registered part (plan, lock, engine, in that order of registration) is quiesced, each waited for at most 20 s:
   the plan reads NO_PLAN and keeps aside what one release needs; the lock drops what it holds and stays locked; the
   engine runs "Reset Secured" up to its memory step (`SecuredReset.Scope.QUIESCE`: stop, then behind the phrase and
   backup threads) and clears the notification. The parts are asked for again at each step, so a part registered
   meanwhile (the engine is built lazily) is quiesced too, or at the latest before its reopen.
6. Diagnostics stop; the engine's and the plan's folders are deleted without following links; the preferences go; the
   lock's folder last, and only if the other two went (its key is gone, so a lock file left behind reads BROKEN and
   keeps what stayed covered); the keys once more.
7. The marker is removed only if keys and files all went and every part answered its quiesce in time; the latch opens.
8. Each part reopens: the engine as after a first install (NEEDS_PROFILE, or NEEDS_PLAN with the gate), the lock OFF.
9. A pass that didn't get everything (a key or file left, a part that didn't stop in time, a marker that wouldn't go) is
   followed by another, at most 3 in all, each from step 1 again (the marker is written again only if missing). The
   screens hear `onWipeStarted` once and `onWipeEnded` once, after the last pass; the callback answers (Err `STORAGE`
   `INCOMPLETE` when the last pass still left something), and the plan frees this phone's place on its code once, best
   effort, from memory.

`SecuredWipe.state()` is RUNNING during all passes, then IDLE or UNFINISHED. UNFINISHED keeps the marker and the
screens' cover (and the lock's `contentLocked`); the screens offer "Try again", and a new `wipe()` runs the passes
again. The engine makes and restores no profile while the state is not IDLE (the next start would erase it). If the
process dies midway, `SecuredWipes.install`, called first by the app, finds the marker and finishes the keys and files
before any store opens (a marker that says EVERYTHING notes what is owed on our server first, below). When it can't, it
logs `wipe_pending_left`, keeps the marker, starts UNFINISHED, and posts one whole wipe to the main thread, which runs
after the bootstrap has registered the plan, lock and engine.

**Late results:** a part that outlasts its 20 s (in practice an upload of the 12-word backup in flight) finishes after
the latch opens. `BackupStore` notes `WipeLatch.generation` when it is built and at each `forget` (the engine's reopen,
after the backup thread's work), and writes and seals nothing under a newer one, so that upload's answer puts neither
`state`, `server_tag.bin` nor a fresh meta key back. The marker stays in that case, so the next start erases anything
else made meanwhile.

**Erase everything (F7, 8 December 2026).** Owner: "erase shall erase everything fully a to z, no way to get it at all".
With `WipeReach.EVERYTHING` the wipe also owes our server the deletion of the 12-word backup:

- **The note** `noBackupFilesDir/encrogram-erase.owed` (`wipe/OwedErase.kt`): one version byte, then each backup id (64
  lower-case hex characters) and a line break; no key, no word, no tag. It sits beside the marker, in no row of the table:
  no wipe, no pass and no start that finishes one ever deletes it. Ids are only added (merged, newest last, at most 32),
  so a join, a retry or a THIS_PHONE wipe never narrows it. Written through a synced temp file, renamed, folder synced. A
  damaged note keeps the ids that parse; one that can't be parsed (another version byte) is left in place and logged, and
  a later erase writes its own ids over it.
- **Writing it** (`Steps.noteOwed`, on the caller's thread after the marker, before `wipe` returns and before any key
  goes): the ids are read from the disk without the engine (`WipeTargets.noteOwed` over `backupIds`: every id in the
  sealed delete queue, then the current backup's, through a `KeyVault` built for that read). A part that can't be read is
  logged (`wipe_owed_unreadable`) and the rest is still noted; the wipe never fails or waits for this. Then, on the same
  thread, the system job is scheduled (below), inside a catch-all (`wipe_owed_job` if it throws).
- **Join rule:** EVERYTHING that joins a running wipe of either reach (the duress code during an "Erase" from Settings)
  first makes the marker say EVERYTHING, then writes the note, on its own thread, if that wipe's first keys step hasn't
  begun; the keys step waits for both. Once the keys step has begun the ids can't be read any more:
  `wipe_owed_too_late`, nothing written. The marker's reach only widens (EVERYTHING is never written back to
  THIS_PHONE); a marker of the old one-byte form reads THIS_PHONE.
- **A start that finds the marker** (`SecuredWipes.finishPending`): when it says EVERYTHING the ids are noted again
  before the keys go (the process may have died between the marker and the note), without waiting for a key the
  Keystore doesn't hand over at once (this runs on the main thread).
- **Sending it** (`backup/OwedEraseSender.kt`, F9): one sender per process, on its own thread `encrogram-erase-owed`
  (ends while idle), with its own `BackupClient` on the engine's backup address. `backup/OwedEraseBackground.kt` builds it
  in `SecuredWipes.install` (the app passes the address), so nothing of the engine, the SimpleX core or Telegram starts
  for it; the engine uses the same sender. One DELETE per id, newest first (the current backup is noted last; the
  server's rate limit refuses the later requests of a long note first), without the HEAD and tag check of "turn off
  backup" (a phone that still holds the profile uploads again by itself). Triggers: every process start, the system job,
  the note being written, the engine being built, the end of every wipe (`WipePart.AfterWipe`) and every RUNNING,
  whatever the state. 2xx, 404 and 410 take the id out. 429/503 (BUSY) keeps it and the next round comes 15 s later, not
  counted as a failure; a network error or another failure keeps it and the next round waits 15 s, 30 s, 1, 2, 4, 8 min,
  then 15 min. Nothing is sent while the latch is closed, and no id is taken out after a wipe came since the send began.
  A successful restore or upload under a noted id takes it out (the user brought that profile back).
- **The system job** (`OwedEraseJobService`, id `0x456EFFF5`, in this module's manifest, `BIND_JOB_SERVICE`, not
  exported): any network, persisted across a reboot only when `RECEIVE_BOOT_COMPLETED` is granted (asked at run time).
  `backup/OwedEraseJob.kt` is its table: after every round, a note that still owes and no job: schedule; no longer owes
  and a job waiting: cancel. A run is one round, ending with "run again" exactly while the note owes; a stopped run
  asks the same. Telegram's `KeepAliveJob` uses 1000 and Google's transport library an Adler-32 checksum (low 16 bits
  below `0xFFF1`), so the id can't meet theirs; a job of another service on it is never replaced
  (`erase_owed_job_id_taken`). No `cancelAll` was found in Telegram's code or that library (checked 8 December 2026);
  if one ever runs, the next start puts the job back.
- Logs: `erase_owed_sent` (count), `erase_owed_gone`, `erase_owed_failed` (HTTP code, 0 for no connection),
  `erase_owed_wait`, `erase_owed_job_scheduled` (1 persisted, 0 not), `erase_owed_job_start`, `erase_owed_job_end` (1:
  run again), `erase_owed_job_stopped`, `erase_owed_job_cancelled`; never an id.

**Known limits:** a wipe can't promise that flash storage keeps no remains; destroying the keys first is what makes
them unreadable. Only `BackupStore` checks the generation: other writers rely on the latch and on the engine being
quiesced before the deletes. EVERYTHING: offline, the server copy stays until the phone has a connection; a phone that
never connects again never sends it. A force-stopped app loses its job until its next start. Without
`RECEIVE_BOOT_COMPLETED` the job doesn't outlive a reboot (the next start schedules it again). The system may hold the
job back (Doze, standby buckets). A restore under a noted id releases it on the engine thread right after the restore
commits: a crash between the two, or a round that read the note just before the release, can still delete the restored
copy on our server, until the restored profile's next upload (one is owed at once). A server that answers 503 for good
is asked every 15 s while the process lives. With a Telegram account, a process the job starts runs Telegram's usual
start, as any start does. A build with no backup
address sends nothing and keeps no job; a backup key the Keystore can't open at the erase leaves that id out of the note
(logged); a duress code joined after the keys step adds nothing (an earlier note stays); what other phones already hold
(messages, the name in their lists) is out of reach.

## Lock (7 December 2026)

**Lock** (`app.encrogram.core.lock`, behind `SecuredLock` for screens and `LockAccess` for the engine). Built by `SecuredLocks.create(context)` after `SecuredWipes.install` and `SecuredPlans.create`, before the engine. The passcode and duress code are locks on the screen, not extra encryption. Only PBKDF2-HMAC-SHA512 check values are kept (16-byte salt, rounds stored with each value), in `noBackupFilesDir/encrogram_lock/lock.bin`, sealed under the Keystore alias `encrogram_secured_lock`. Every typed secret goes through `LockMachine.attempt`: the duress code first (erase), then the count is written to disk, then the check (waits: `AttemptPolicy`). On a phone with a passcode and no duress code a decoy check of the same cost runs in its place, so every attempt (a wait's answer included) costs the same key stretches whether or not a duress code is set; the table in `LockMachine` lists the runs per row. A build with no wipe installed never answers WIPED: the duress code counts as a wrong code, and one line is logged. A file that can't be read is BROKEN, never OFF. The count is written to a synced temp file, renamed, and the folder synced (`wipe/DurableFiles`), so a counted attempt survives a power cut.

Waits run on the lock's own clock (`lock/LockClock.kt`, not `PlanClock`): the wall clock only while there is no mark yet, then `elapsedRealtime` alone, and after a reboot the stored mark plus the time since boot. A phone clock set forward or back never shortens a wait, and a restart makes it longer, never shorter. Reading the file takes the stored mark, stepped; it is never merged with a mark taken before the read. "Try again in" (`waitUntilMs`) is wall-clock time made when asked: the wall clock now plus what is left of the wait on the lock clock.

The duress answer moves the session to ERASING at once (locked, and no event moves it), and the wipe's marker is written before WIPED is answered. The lock takes part in the wipe as part "lock": its quiesce keeps it locked and drops what it holds, its reopen reads the absent file (OFF). Both repeat safely when the wipe makes several passes (quiesce, reopen, quiesce, reopen): a reopen that a later quiesce overtook reads nothing (it answers "being erased"), and a quiesce that only gets the lock after a later reopen changes nothing, so the lock ends as the last pass left it. `contentLocked()` is also true whenever the installed wipe is `wiping()`, from an "Erase" in Settings' first step until its end and while a wipe stays unfinished. It writes nothing while the wipe latch is closed. Thread `encrogram-lock`; `LockAccess` calls block their caller; callbacks arrive on the main thread.

**No profile while a wipe is owed.** The engine asks the installed wipe's `state()` the way the lock asks `wiping()` (a constructor probe; IDLE when none is installed). While it isn't IDLE, `createProfile` and `restore` (the 12 words; asked before the fetch and again before the import) refuse and send nothing to the core: the wipe's marker is still on disk, and the next start would erase whatever was made over it. RUNNING (or a probe that throws) answers the engine's neutral "not running yet" (`ErrorMapper.notRunning(STARTING)`): a wipe after a duress code can still be running when the first-run page shows, and nothing on screen may mention erasing. UNFINISHED answers STORAGE with `WipeMachine.INCOMPLETE` (the screens show their own page then; this is the backstop).

**"Not known" is never "none"** (review rk4, finding 1). `LockAccess.joinLink(group)` answers only from a record it has read: the kept locked link, or null when none is kept. While the file is still loading (the first read not done, or its first wait already over), can't be read (BROKEN, which a passing Keystore error also gives) or is being erased, it throws `IOException`. The engine then deletes, replaces, forgets and hands out no link of that group (see the next section).

## Group passwords and the read gate (7 December 2026)

Design: `research/locks-and-duress.md` §3.2-3.3. Contract: `SecuredEngine.connect(link, password, …)`, `groupProtection`,
`setJoinPassword`, `setOpenPassword`, `openGroup`, `closeGroup`, `ChatSummary.joinPassword / openPassword / contentLocked`.
The pure parts are `internal/ReadGate.kt`, `internal/GroupLinkLock.kt` and `internal/GroupLock.kt`; the engine only wires
them to the lock (`LockAccess`). Honest wording: the passcode and a group's "password to open" are locks on the screen,
not extra encryption; a "password to join" locks the invite link only.

**Read gate** (`ReadGate.locked`): a chat's content is covered while the passcode session is locked, or, for a group
with a "password to open" (a damaged value counts as on), until it is typed in this session. Then `messages` (both, text
search included), `messageInfo`, `readMediaBytes` and `openMediaForPlayback` answer `LOCKED`; `markRead` does nothing;
`chats()` keeps name, photo, time, unread count, kind, mute and pin and drops the preview (`ReadGate.cover`,
`contentLocked = true`). Only rows leaving the engine are covered (`publishChats`); the engine's own rows stay whole.
The lock's session listener republishes the list on the engine thread whenever the passcode or a group's open mark
changes, and `chats()` itself checks each row against the lock as it is at that moment (`ReadGate.coverNow`), so a
row is covered from the instant the lock locks, not from the next publish. Write calls that would hand a covered
message back are refused with `LOCKED` too: every `itemAction` on a covered chat (forward, edit, react, delete: their
answers and `onMessageChanged` carry the message, and their refusals tell whose it is), a forward into a covered chat,
a reply (`sendMessage` / `sendMedia` with `replyToId`: the answer quotes it) and `reportMessage`. Sending without a reply
stays allowed (the answer is the user's own message). `acceptMedia` and `cancelMedia` answer `Unit` and stay allowed:
their file events are the same listener events auto-download makes. A close that arrives any time after `openGroup` was
called wins, before its attempt begins or during the key stretch: `openGroup` reads the lock's close count on the
caller's thread before it queues anything and carries it to the attempt (`lock/GroupCloses.kt`, internal; `LockAccess`
unchanged), and the lock marks the group open only when no close came since (review rk5, finding 2). Listener events are not
withheld: the background notifier and the unread counter keep working (they show counts only); screens drop message
events for a covered chat themselves. Receiving, backup, retention and auto-download go on: it is a lock on the screen.

**Password to join** (`GroupLinkLock`): `https://<our host>/g#p1.<base64url>`, the plain link's token sealed with
AES-256-GCM under HKDF(PBKDF2-HMAC-SHA512, 210 000 rounds). `checkLink` reads it as `NeedsPassword`; plain `connect`
refuses it ("This link needs a password."). `connect(link, password, …)` asks the lock (`LockPurpose.GROUP_LINK`: the
duress code first, not counted) and, only when it opens, joins with the plain link inside; WRONG and WIPED send nothing.
`setJoinPassword` (owner only) replaces the link in this order: old link deleted and the kept locked link forgotten, the
join bit in the profile (with the carrier), a new link, then (with a password) locked and kept in the lock store. A
failure after the new link deletes it again; while the change runs `groupLink` and `deleteGroupLink` refuse, and every
step after the key stretch checks again that the engine still runs before it answers or sends. While the join
password is on, `groupLink` answers the kept locked link and makes nothing, and refuses everyone else
(`GroupRules.linkRefusal`); an owner without the kept link is told the link's password isn't kept on this phone and
can set the password to join again, which makes a new link. Deleting the link, leaving or deleting the group forgets
the kept link. Any phone that sees the join bit on (as read, not a damaged value) and doesn't keep the locked link,
owners included, deletes its own link for that group (`GroupRules.linkMustGo`): on `groupUpdated`, at the start, and at
later list loads until the link is known gone ("not found" counts as gone), at most one delete at a time per group.
A delete that failed is not sent again at each list load: the group waits until `GroupRules.LINK_DROP_RETRY_MS`
(10 minutes of `elapsedRealtime`) has passed, or until the engine next reaches RUNNING (the `linkDrops` table in
`SimplexSecuredEngine.dropOwnLinkIfJoinLocked`).

While the lock can't say whether it keeps a group's locked link (`KeptLink.Unknown`): the drop above skips the group and
records nothing, so a later load asks again once the lock reads; `groupLink`, `deleteGroupLink`, `setJoinPassword`
(before its first delete) and `setOpenPassword` (which writes the join bit this phone knows over a damaged value) refuse
with "Secured can't read this group's link right now. Try again in a moment."; `groupProtection` and the list's
`joinPassword` show the join bit as the group's profile has it. Leaving or deleting the group goes on, and its forget is
tried anyway: a kept link that stays is never handed out again.

Known limit: the locked link lives only in the lock's file on the owner's phone, outside the 12-word backup. An owner
who restores, or erases Secured on the phone and restores, no longer keeps it, so at the first list load the phone
deletes the group's link like any phone without it, and the owner must set the password to join again to get a new
one. Locked links already shared stop working; the app says so only on the group's link sheet.

**Password to open** (`GroupLock`): `fullName = "enc1:" + base64url(version, flags, [salt, rounds, check value])`, the
check value only while "open" is on. Written by the owner through the same "profile as stored now" update as the photo
and the timer, the other switch kept; read from every group's profile at each list load. A value with our prefix that
can't be read is damaged: covered, and nothing opens it; the owner sets the password to open again (a join change is
refused until then, as rewriting the value would turn "open" off for everyone). A check value asking for fewer rounds
than ours or more than twice ours (`GroupLock.ROUNDS`) is damaged too, so a hostile owner can't make each try hold the
phrase thread for long. `openGroup` asks the lock
(`LockPurpose.GROUP_OPEN`: duress code first, counted); a group with no such password opens without asking.
`GroupLock.CARRIER_ENABLED` switches the whole carrier off: then "password to open" is NOT_ALLOWED and nothing is read
from or written to `fullName`. Our screens never show `fullName`; members see the generic "group updated" row.
Known limit (inferred from the core's sources, not tested): someone who joins through an admin may get their first
group profile from that admin, so an admin running a modified app can leave the password to open off on that one
joiner's phone until the owner's next profile change; that admin can read the group anyway.

**Threads and secrets:** key stretching (opening or locking a link, making a check value, the lock's attempt) runs on
the phrase thread, never on the engine or network thread. Typed passwords are copied in and the caller's array
overwritten at once; the copy is overwritten after its use and in any case when the call answers. During a wipe these
calls answer like every other call (the engine is STARTING). Logs carry fixed tags only: never a link, a password, a
`fullName`, a check value or a chat id.

## Fetching the native libraries

```bash
encrogram/tools/fetch-simplex-libs.sh
```

Downloads `simplex-aarch64.apk` from the simplex-chat v7.1.4 GitHub release, checks its SHA-256
(`6339d21c…df42`, pinned in the script) and the three library checksums, extracts only `libsimplex.so`, `libsupport.so` and
`libapp-lib.so` into `src/main/jniLibs/arm64-v8a/` (git-ignored) and deletes the APK. arm64 only.

## Tests

`encrogram/tools/build.sh :encrogram-core:testDebugUnitTest` — JVM tests for reply/event parsing (samples shaped
after `bots/api` and the core's types), status mapping, link checks, command strings, the relay lock-down planner,
and for v2: every new command string (`CommandsTest`), item replies and events including "a deleted message never
carries text" (`ItemEventsTest`), row fields, sort order, archive store and read-modify-write of settings and
preferences (`ChatListTest`), the profile preference merge (`ProfileMergeTest`), and input rules: reactions,
search sanitising, reply budget, security codes, page windows (`InputRulesTest`).

## Logging

Only `SecuredLog`: a fixed event name, an optional engine type tag (e.g. `errorAgent.SMP.AUTH`) and a count.
No free-text parameter; exceptions are reduced to their class name. Never message text, names, links, server
addresses or keys.

## MVP limitations (fix before real users)

- **Prebuilt libraries.** Taken from the official release APK, pinned by checksum, not built by us. No core
  patches, so relays are set at runtime.
- **Runtime server config can fail open in two engine paths** (`research/simplex-capabilities.md` §4): the core
  falls back to random preset servers whenever a user's effective server list becomes empty
  (`useServerCfgs`), and the agent's `mkUserServers`/`knownHosts` can use disabled servers when no enabled server
  has a role. We verify on every start that this cannot happen with the stored config, but nothing in the
  engine enforces it afterwards. The real fix is the preset fork plus a transport-level allowlist (§4.2, §4.4).
- **Foreign relays.** With `smp-proxy=unknown` and no fallback the phone never opens a connection to an unknown
  SMP relay, and our relay's forwarding block is live (see `LOG.md`), so it no longer forwards to foreign relays.
  Links to other relays are refused before connecting.
- **Channel and relay links** (`/c`, `/r`) are reported as `Malformed` by `checkLink`. One-time invites, contact
  addresses and group links (`/g`) are accepted.
- New-user window: a brand-new user is seeded with presets until step 4 finishes. That window is now covered by
  the first-run lock (all traffic forced to a closed local SOCKS port until our servers are verified). Checked
  against simplexmq v7.0.1 source; the core's exact pinned revision isn't available locally, and it hasn't
  been watched on a device yet.
- Contacts whose reply inbox is on a public relay are reached through our relay (it forwards). Task b1 on
  `docs/tasks.md` disables such contacts.
- Input limits: display names up to 50 code points, messages up to 13,000 bytes of JSON-escaped UTF-8 (below the
  core's uncompressed message limit).
- The GHC runtime (`-A64m -H64m`, fixed in the prebuilt glue) runs inside Telegram's process and cannot be
  restarted; `stop()` stops the chat and closes the store, and a later `start()` opens a new controller.
- The passphrase is a Java `String` and cannot be wiped from memory. Telegram's manifest allows backup; our app
  manifest excludes `encrogram_secured_keys` and `encrogram_secured_ui` from cloud backup and device transfer
  (`app/src/main/res/xml/encrogram_*_rules.xml`), and the databases live in `noBackupFilesDir`.
- The JNI glue's returned C strings are never freed (upstream defect, small leak per call).
- A reply keeps the quoted text (it is part of the reply's own message), so `replyTo.text` can still show text of a
  message that was later deleted. Hiding it needs a lookup per quote; not done yet.
- `/_profile` merge drops `localBadge` (it has a different shape from Profile's `badge`). Encrogram never sets a
  badge, so nothing is lost today; revisit if badges are ever used.
- Action commands that go over the network (send, edit, delete for everyone, reactions, forward, profile and
  preference updates) hold the engine thread like sends do.

SimpleX Chat is AGPL v3: keep its notices and publish the source of what we ship.
