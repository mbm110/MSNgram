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

Detection: `MessagesController.processUpdateArray` collects deleted ids per dialog; the
moment before those messages are dropped from memory the controller calls
`msngramSaveDeleted(dialogId, ids)`, which resolves each `MessageObject` (from
`dialogMessagesByIds` when the update carries no peer, otherwise from `dialogMessage`)
and hands it to `SavedMessageStorage`. For private chats the update has no peer, so the
dialog id is taken from the message itself.

Storage: `com/msngram/saved/SavedMessageStorage.java`, a `SQLiteOpenHelper` over its own
file `msngram_saved.db` (version 1). The `TLRPC.Message` is stored as a serialized blob
plus a text column for list rendering. A unique index on
`(account, dialog_id, message_id)` makes a repeated deletion of the same message a no-op,
and each dialog keeps at most 2000 rows (oldest dropped first).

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
intercepted right before the new revision replaces the old one. `msngramSaveEdit` resolves the
message object still in memory (which holds the previous text), compares texts, and hands both
the previous `TLRPC.Message` and the incoming one to storage. The comparison prevents an
identical re-delivery of the same edit from creating a duplicate row.

Storage: same file, schema version 2. `onUpgrade` is additive (`CREATE TABLE IF NOT EXISTS
edits`), it never drops a table and never rewrites a row, so rows written by a build with
version 1 of the schema survive untouched. A row is keyed by
`(account, dialog_id, message_id, edit_date)`, so a repeated update is ignored, and the same
per-dialog row cap applies.

Both revisions are serialized synchronously before the work leaves the calling thread, which
matters here: the in-memory `TLRPC.Message` is mutated in place by the update path, so a lazy
serialization would capture the already-edited text and lose the original.

UI: `com/msngram/saved/SavedEditsActivity.java`, opened from the profile overflow menu of a
chat ("Edit history"). Each row is one revision; tapping it shows the text before and after
the edit with the edit timestamp. Read-only, device-only.

Verification: the same migration script covers version 1 → 2, asserting the row count, ids,
texts and the untouched chat database, plus idempotent re-run and duplicate rejection.

## Not yet ported

Remaining requested features (message filters, save media, last-seen date, translucency of
deleted messages, message database size and clear, upload/download speed boost) are still
unported. They are added as separate commits, one feature per commit, each with its own
compile verification.

Known limits of the two features above: a message is only saved if its `MessageObject` is still
in memory when the update arrives, so a deletion or edit that happens while the chat was never
opened in this session has nothing to copy. Edits are reachable as a per-chat list; a
per-message entry point in the message context menu is not wired yet.

## Blocker

A signed release APK cannot be produced from the VPS (no Android SDK). Signing is
exercised only in CI, which needs the `WEBPROXY_*` secrets described above.
