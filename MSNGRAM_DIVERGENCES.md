# MSNGRAM_DIVERGENCES

Every intentional difference between this branch and the upstream base is listed here.
Base: `NextAlone/Nagram` tag `1261` (commit `a1985a39`), imported verbatim.

## Identity

| Area | Upstream `1261` | MSNgram |
| --- | --- | --- |
| `APP_PACKAGE` | `org.telegram.messenger` | `com.msngram.messenger` |
| `APP_VERSION_NAME` | `13.2.2` | `13.2.2` (unchanged) |
| `APP_VERSION_CODE` | `7303` | `1273` |
| `AppName` / `AppNameBeta` | `Telegram` / `Telegram Beta` | `MSNgram` / `MSNgram Beta` |
| `versionCode` in `TMessagesProj/build.gradle` | hardcoded `1261` | `APP_VERSION_CODE.toInteger()` so the gradle property is authoritative |
| Release keystore | upstream dev key (`8b1f825a…`) | MSNgram release key (`b8485e55…`), same key as all previous MSNgram APKs so installed builds upgrade in place |
| Signing credentials | `KEYSTORE_PASS` / `ALIAS_NAME` / `ALIAS_PASS` | same, with fallback to the repository secrets `WEBPROXY_KEYSTORE_PASSWORD` / `WEBPROXY_KEY_ALIAS` |

Launcher icons: every `ic_launcher_nagram*` resource keeps its resource name (so the
manifest, the activity aliases and the in-app icon chooser keep working unchanged)
but its artwork is replaced by the MSNgram artwork taken from the previous branch.
Where MSNgram had no 1:1 variant, the MSNgram default icon is used.

## CI

`.github/workflows/compile-check.yml` is added (upstream has `debug.yml`, `pr.yml`,
`release.yml` only) and contains three MSNgram-specific adaptations:

1. it also runs on `rebase/**` branches;
2. `scripts/test-localization-generator.py` is only invoked when it exists, because
   that script is an MSNgram addition that is absent on the verbatim base;
3. the `TMessagesProj_Modules/media` build-file rewrite is skipped on the verbatim
   base, because that rewrite targets the newer media submodule pin and breaks the
   pin that tag `1261` ships.

## Feature ports

### 1. Ghost Mode — per-chat exclusions

Upstream `1261` already ships Ghost Mode itself: the toggles
(`NekoConfig.sendReadMessagePackets`, `sendOnlinePackets`, `sendUploadProgress`,
`sendReadStoryPackets`, `sendOfflineAfterOnline`, `markReadAfterSend`), the
`ConnectionsManager.ayuGhostShouldSend` hook and the `NekoGhostModeActivity` screen.
The port therefore only fills the real gap:

* `com/radolyn/ayugram/utils/AyuGhostPreferences.java` — per-chat exclusion flags
  stored in `NekoConfig.preferences`, cached in memory, keyed by absolute dialog id.
* `ConnectionsManager.ayuGhostShouldSend` — now resolves the dialog of the outgoing
  request (`ayuGhostDialogId`) and still sends read receipts / typing status for chats
  the user excluded. Requests whose chat cannot be resolved keep the previous
  behaviour (suppressed while Ghost Mode is on).
* `tw/nekomimi/nekogram/menu/ghostmode/GhostModeExclusionPopupWrapper.java` and a
  `Ghost Mode` entry in the profile's overflow menu (`ProfileActivity`), offering
  *Default / exclude read receipts / exclude typing*. Hidden for broadcast channels.

Strings `GhostModeExcludeRead` and `GhostModeExcludeTyping` live in
`values/strings_na.xml` (`GhostMode` already existed there) with Persian
translations in `values-fa/strings.xml`.

### 2. Save Deleted Messages

Detection and capture: every message that arrives through the update loop is written to storage
immediately (`msngramRememberMessage` → `SavedMessageStorage.rememberMessage`), before any UI is
involved. The chat therefore does not have to be open, and the message does not have to be in
memory, for a later deletion to be recoverable.

When the server reports a deletion (`TL_updateDeleteMessages` / `TL_updateDeleteChannelMessages`
and the `deletedMessages` path), `msngramSaveDeleted` marks the stored row as deleted and records
the deletion time. If the message was never seen in memory, its body is read from the local
message cache on the storage thread (`MessagesStorage.getMessage(dialogId, messageId)`) instead
of being skipped; only when that also returns nothing is the deletion lost.

Secret messages, self-destructing messages and service actions are deliberately not stored.

Storage: `com/msngram/saved/SavedMessageStorage.java`, a `SQLiteOpenHelper` over its own
file `msngram_saved.db` (schema 3). The `TLRPC.Message` is stored as a serialized blob
plus a text column for list rendering. A unique index on
`(account, dialog_id, message_id)` makes a repeated write of the same message a no-op,
and each dialog keeps at most 2000 rows (oldest dropped first). Schema 1 rows live in
`deleted`; on upgrade they are copied into `messages` with `deleted = 1` and the old table
is kept as a safety copy — nothing is dropped and no row is rewritten.

Why a separate file: the main `cache4.db`, its schema and its migration path are not
touched at all, so a saved-message feature can never rewrite or lose chat history.
Migrations here are additive only (`CREATE ... IF NOT EXISTS`); `onDowngrade` is a no-op
instead of the usual drop-and-recreate.

UI: `com/msngram/saved/SavedMessagesActivity.java`, opened from the profile overflow menu
of a chat ("Deleted messages"). It lists date + text of every saved deleted message and
shows the full message in a dialog. The screen is read-only.

Verification: `scripts/msngram-migration-test.py` builds a copy of a database as an older
build leaves it (40 saved rows + a 500-row chat history file next to it), runs the same
DDL that `onUpgrade` runs, and asserts that no row, id, text or hash of the chat database
changed, that re-running the DDL is a byte-identical no-op, and that duplicate inserts are
ignored. It runs on copies only; it never opens a real database.

### 3. Save Edits History

Detection: in the same update loop, `TL_updateEditMessage` / `TL_updateEditChannelMessage` are
intercepted before the new revision replaces the old one. Text comparison prevents an identical
re-delivery of the same edit from creating a duplicate row.

Two paths, so the feature never depends on the chat being open:

- the previous revision is in memory → `msngramSaveEdit` hands both messages to storage;
- it is not → `saveEditFromStored` reads the text captured when the message first arrived and
  uses it as "before", so an edit in a chat that was never opened is still recorded.

Storage: same file, schema 3. `onUpgrade` is additive (`CREATE TABLE IF NOT EXISTS`), it never
drops a table and never rewrites a row. A row is keyed by
`(account, dialog_id, message_id, edit_date)`, so a repeated update is ignored, and the same
per-dialog row cap applies. After a revision is stored, the `messages` row is advanced to the new
text, so the next edit of the same message reports the correct "before".

Both revisions are serialized synchronously before the work leaves the calling thread, which
matters here: the in-memory `TLRPC.Message` is mutated in place by the update path, so a lazy
serialization would capture the already-edited text and lose the original.

UI: `com/msngram/saved/SavedEditsActivity.java`, opened from the profile overflow menu of a
chat ("Edit history"). Each row is one revision; tapping it shows the text before and after
the edit with the edit timestamp. Read-only, device-only.

Verification: the same migration script covers version 1 → 3 and 2 → 3, asserting the row count,
ids, texts and the untouched chat database, plus idempotent re-run and duplicate rejection.

### 4. Carry-over of the previous build's saved history

The previous MSNgram build kept deleted messages and edit revisions in a Room database called
`ayu-data` with the tables `deletedmessage` and `editedmessage`. Leaving that file behind would
orphan the history the user already had, so `com/msngram/saved/LegacyAyuImporter.java` imports it
into `msngram_saved.db` once per account.

How: the file is never opened in place. Room runs it in WAL mode, so the main file plus its
`-wal`/`-shm` sidecars are copied to `cache/msngram-legacy/`, only the copy is opened (read-write,
so the write-ahead log can be applied), and the copy is deleted afterwards.

Every one of the 38 columns of `DeletedMessage` and `EditedMessage` is mapped by name onto a
mirror column of the same type in `messages`/`edits`, so media paths, text entities, sender,
topic, reply and quote, grouped id, document and thumbnail blobs, mime type, reply keyboard and
`entityCreateDate` all survive; the serialized blob is the only field that cannot be carried,
because the previous build stored entity data in those columns instead. `EditedMessage` rows hold
the version *before* the edit, which is what `edits` already stores.

Rows are attached to the account whose Telegram user id they carry, never to the account that
happens to be active. Rows whose `userId` belongs to no configured account are left alone and
counted. A live row that already holds the same message is adopted once (its legacy columns are
filled and it is flagged deleted) instead of being duplicated.

The whole import is one transaction. A missing table, a missing column or a row-level error
aborts it and rolls everything back, the "done" mark is not written, and the next launch retries;
the mark key is versioned (`msngram_legacy_ayu_v4_`), so an import finished by an earlier,
partial build runs again in full.

Verification: `scripts/msngram-migration-test.py` builds a legacy `ayu-data` from the real Room
schema (all 38 columns, `fakeId` primary key, `DeletedMessageReaction`), with two accounts plus an
unknown one, media paths, text entities, replies and reactions, and asserts: routing per user id,
unknown rows counted and not imported, all 38 columns equal after the move, reactions attached to
their message, a second run inserting nothing, a live row adopted without duplication, three
failure modes (missing column, missing table, error mid-import) leaving the database untouched and
retryable, and the legacy file's hash unchanged.

### 5. Message filters

The filter feature is not a port: the base already ships it. `tw/nekomimi/nekogram/helpers/AyuFilter.java`
stores regex rules, `RegexFiltersSettingActivity` and `RegexFilterEditActivity` provide the list and
the editor, rules can be enabled or disabled per chat, and the result is applied in `ChatActivity`,
`DialogCell` (chat list preview) and `DownloadController` (filtered media is not downloaded). The
global entry sits in the experimental settings, the per-chat entry in the chat's profile menu.

What was hardened here beyond Ayu: each rule matches inside a text window that shrinks when a
match exceeds a 5 ms budget, matching runs on a bounded pool with a 50 ms hard timeout, and a rule
that is still too slow after shrinking is disabled instead of being retried on every message. A
result that could not be computed because the pool was busy is never cached as "not filtered".

### 6. Saved last-seen date

`msngram_saved.db` schema 5 adds `last_seen (account, user_id, last_seen, online, updated)`.
`MessagesController` records the timestamp of a raw `userStatusOffline` update before it is
normalised into "recently"/"a week ago", skipping the account's own user id.
`LocaleController.formatUserStatus` — the single funnel every screen uses for a status line —
falls back to the stored value for exactly those vague statuses, so a profile keeps showing the
real date instead of "last seen recently". Values in the future are ignored, and an older update
can never overwrite a newer timestamp.

Reads never open the database on the UI thread: until the file is open, the lookup returns 0 and
queues the open on the background executor, because `formatUserStatus` runs while a profile is
being drawn.

The previous build's `LastSeenEntity` table is deliberately *not* imported: its `userId` column
has no account marker, so its rows cannot be attributed to an account without guessing.

## Not yet ported

Remaining requested features (save media, save bot messages, save in bot chats, translucency of
deleted messages, icon-or-text for deleted messages, message database size and clear,
upload/download speed boost) are still unported. They are added as separate commits, one feature
per commit, each with its own compile verification.

Known limits of the two features above: a message is not saved when it is a secret message, a
self-destructing message or a service action; edits are reachable as a per-chat list, a
per-message entry point in the message context menu is not wired yet.

## Blocker

A signed release APK cannot be produced from the VPS (no Android SDK). Signing is
exercised only in CI, which needs the `WEBPROXY_*` secrets described above.
