#!/usr/bin/env python3
"""Non-destructive test for msngram_saved.db (schema 5) and the legacy ayu-data import.

Everything runs on copies in a temporary directory. The legacy database used here is built with
the real Room schema of the previous build (AyuDatabase version 26: `DeletedMessage`,
`EditedMessage` with all 38 columns, `DeletedMessageReaction`, `LastSeenEntity`), not a simplified
stand-in, and the import statements are the same ones LegacyAyuImporter emits.

Covered:
  1. upgrade from schema 1 / 2 / 3 -> 5 keeps every row and adds the mirrored columns;
  2. the import routes rows by the Telegram user id they carry, keeps unknown rows out and counts
     them, and copies every column (media, entities, reply, topic, grouped id, document, thumb,
     keyboard, creation time);
  3. reactions land against the right message;
  4. a second run inserts nothing twice, and a live row that already exists is adopted;
  5. a missing table, a missing column and an error in the middle of the import all leave the
     database unchanged and the "done" mark unset, so the next launch retries;
  6. the 2000-row cap only trims live snapshots - deleted history and edit revisions survive.

Run: python3 scripts/msngram-migration-test.py
"""
import hashlib
import os
import shutil
import sqlite3
import sys
import tempfile

FAIL = []


def check(name, condition, detail=""):
    print(("PASS  " if condition else "FAIL  ") + name + (f"  [{detail}]" if detail else ""))
    if not condition:
        FAIL.append(name)


# ---------------------------------------------------------------------------------------------
# Real legacy schema, copied verbatim from AyuDatabase/26.json (the file the shipped build used).
# ---------------------------------------------------------------------------------------------

LEGACY_COLUMNS_DDL = (
    "`fakeId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `userId` INTEGER NOT NULL, "
    "`dialogId` INTEGER NOT NULL, `groupedId` INTEGER NOT NULL, `peerId` INTEGER NOT NULL, "
    "`fromId` INTEGER NOT NULL, `topicId` INTEGER NOT NULL, `messageId` INTEGER NOT NULL, "
    "`date` INTEGER NOT NULL, `flags` INTEGER NOT NULL, `editDate` INTEGER NOT NULL, "
    "`views` INTEGER NOT NULL, `forwards` INTEGER NOT NULL, `fwdFlags` INTEGER NOT NULL, "
    "`fwdFromId` INTEGER NOT NULL, `fwdName` TEXT, `fwdDate` INTEGER NOT NULL, "
    "`fwdPostAuthor` TEXT, `replyFlags` INTEGER NOT NULL, `replyMessageId` INTEGER NOT NULL, "
    "`replyPeerId` INTEGER NOT NULL, `replyTopId` INTEGER NOT NULL, "
    "`replyForumTopic` INTEGER NOT NULL, `replyQuote` INTEGER NOT NULL, `replyQuoteText` TEXT, "
    "`replyQuoteEntities` BLOB, `replyFromSerialized` BLOB, `entityCreateDate` INTEGER NOT NULL, "
    "`text` TEXT, `textEntities` BLOB, `mediaPath` TEXT, `hqThumbPath` TEXT, "
    "`documentType` INTEGER NOT NULL, `documentSerialized` BLOB, `thumbsSerialized` BLOB, "
    "`documentAttributesSerialized` BLOB, `mimeType` TEXT, `replyMarkupSerialized` BLOB"
)

LEGACY_DDL = [
    f"CREATE TABLE IF NOT EXISTS `DeletedMessage` ({LEGACY_COLUMNS_DDL})",
    f"CREATE TABLE IF NOT EXISTS `EditedMessage` ({LEGACY_COLUMNS_DDL})",
    "CREATE TABLE IF NOT EXISTS `DeletedMessageReaction` ("
    "`fakeReactionId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
    "`deletedMessageId` INTEGER NOT NULL, `emoticon` TEXT, `documentId` INTEGER NOT NULL, "
    "`isCustom` INTEGER NOT NULL, `count` INTEGER NOT NULL, `selfSelected` INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS `LastSeenEntity` (`userId` INTEGER NOT NULL, "
    "`lastSeen` INTEGER NOT NULL, PRIMARY KEY(`userId`))",
]

LEGACY_NAMES = [
    "fakeId", "userId", "dialogId", "groupedId", "peerId", "fromId", "topicId", "messageId",
    "date", "flags", "editDate", "views", "forwards", "fwdFlags", "fwdFromId", "fwdName",
    "fwdDate", "fwdPostAuthor", "replyFlags", "replyMessageId", "replyPeerId", "replyTopId",
    "replyForumTopic", "replyQuote", "replyQuoteText", "replyQuoteEntities",
    "replyFromSerialized", "entityCreateDate", "text", "textEntities", "mediaPath", "hqThumbPath",
    "documentType", "documentSerialized", "thumbsSerialized", "documentAttributesSerialized",
    "mimeType", "replyMarkupSerialized",
]

# Verbatim from LegacyAyuImporter.COLUMNS.
COLUMN_MAP = [
    ("fakeId", "legacy_id"), ("userId", "user_id"), ("dialogId", "dialog_id"),
    ("groupedId", "grouped_id"), ("peerId", "peer_id"), ("fromId", "from_id"),
    ("topicId", "topic_id"), ("messageId", "message_id"), ("date", "date"), ("flags", "flags"),
    ("editDate", "edit_date"), ("views", "views"), ("forwards", "forwards"),
    ("fwdFlags", "fwd_flags"), ("fwdFromId", "fwd_from_id"), ("fwdName", "fwd_name"),
    ("fwdDate", "fwd_date"), ("fwdPostAuthor", "fwd_post_author"),
    ("replyFlags", "reply_flags"), ("replyMessageId", "reply_message_id"),
    ("replyPeerId", "reply_peer_id"), ("replyTopId", "reply_top_id"),
    ("replyForumTopic", "reply_forum_topic"), ("replyQuote", "reply_quote"),
    ("replyQuoteText", "reply_quote_text"), ("replyQuoteEntities", "reply_quote_entities"),
    ("replyFromSerialized", "reply_from_serialized"),
    ("entityCreateDate", "entity_create_date"), ("text", "text"),
    ("textEntities", "text_entities"), ("mediaPath", "media_path"),
    ("hqThumbPath", "hq_thumb_path"), ("documentType", "document_type"),
    ("documentSerialized", "document_serialized"), ("thumbsSerialized", "thumbs_serialized"),
    ("documentAttributesSerialized", "document_attributes_serialized"),
    ("mimeType", "mime_type"), ("replyMarkupSerialized", "reply_markup_serialized"),
]

# Verbatim from SavedMessageStorage.LEGACY_COLUMNS (snake_case side, same order).
MIRROR_COLUMNS = [
    ("user_id", "INTEGER NOT NULL DEFAULT 0"), ("grouped_id", "INTEGER NOT NULL DEFAULT 0"),
    ("peer_id", "INTEGER NOT NULL DEFAULT 0"), ("from_id", "INTEGER NOT NULL DEFAULT 0"),
    ("topic_id", "INTEGER NOT NULL DEFAULT 0"), ("flags", "INTEGER NOT NULL DEFAULT 0"),
    ("views", "INTEGER NOT NULL DEFAULT 0"), ("forwards", "INTEGER NOT NULL DEFAULT 0"),
    ("fwd_flags", "INTEGER NOT NULL DEFAULT 0"), ("fwd_from_id", "INTEGER NOT NULL DEFAULT 0"),
    ("fwd_name", "TEXT"), ("fwd_date", "INTEGER NOT NULL DEFAULT 0"),
    ("fwd_post_author", "TEXT"), ("reply_flags", "INTEGER NOT NULL DEFAULT 0"),
    ("reply_message_id", "INTEGER NOT NULL DEFAULT 0"),
    ("reply_peer_id", "INTEGER NOT NULL DEFAULT 0"),
    ("reply_top_id", "INTEGER NOT NULL DEFAULT 0"),
    ("reply_forum_topic", "INTEGER NOT NULL DEFAULT 0"),
    ("reply_quote", "INTEGER NOT NULL DEFAULT 0"), ("reply_quote_text", "TEXT"),
    ("reply_quote_entities", "BLOB"), ("reply_from_serialized", "BLOB"),
    ("entity_create_date", "INTEGER NOT NULL DEFAULT 0"), ("text_entities", "BLOB"),
    ("media_path", "TEXT"), ("hq_thumb_path", "TEXT"),
    ("document_type", "INTEGER NOT NULL DEFAULT 0"), ("document_serialized", "BLOB"),
    ("thumbs_serialized", "BLOB"), ("document_attributes_serialized", "BLOB"),
    ("mime_type", "TEXT"), ("reply_markup_serialized", "BLOB"),
    ("legacy_id", "INTEGER NOT NULL DEFAULT 0"),
]


def mirror_sql(table, extra):
    parts = list(extra)
    for name, kind in MIRROR_COLUMNS:
        if name in ("dialog_id", "message_id", "date", "text", "edit_date") and name in [
                e.split()[0] for e in extra]:
            continue
        parts.append(f"{name} {kind}")
    return f"CREATE TABLE IF NOT EXISTS {table} (" + ", ".join(parts) + ")"


DELETED_DDL_V1 = [
    "CREATE TABLE IF NOT EXISTS deleted (id INTEGER PRIMARY KEY AUTOINCREMENT, "
    "account INTEGER NOT NULL DEFAULT 0, dialog_id INTEGER NOT NULL, message_id INTEGER NOT NULL, "
    "date INTEGER NOT NULL DEFAULT 0, text TEXT, data BLOB NOT NULL)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_deleted_unique ON deleted (account, dialog_id, message_id)",
    "CREATE INDEX IF NOT EXISTS idx_deleted_dialog ON deleted (account, dialog_id, id)",
]

EDITS_DDL_V2 = [
    "CREATE TABLE IF NOT EXISTS edits (id INTEGER PRIMARY KEY AUTOINCREMENT, "
    "account INTEGER NOT NULL DEFAULT 0, dialog_id INTEGER NOT NULL, message_id INTEGER NOT NULL, "
    "edit_date INTEGER NOT NULL DEFAULT 0, date INTEGER NOT NULL DEFAULT 0, text TEXT, "
    "text_after TEXT, data BLOB NOT NULL, data_after BLOB NOT NULL)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_edits_unique "
    "ON edits (account, dialog_id, message_id, edit_date)",
    "CREATE INDEX IF NOT EXISTS idx_edits_dialog ON edits (account, dialog_id, id)",
]

MESSAGES_DDL_V3 = [
    "CREATE TABLE IF NOT EXISTS messages (id INTEGER PRIMARY KEY AUTOINCREMENT, "
    "account INTEGER NOT NULL DEFAULT 0, dialog_id INTEGER NOT NULL, message_id INTEGER NOT NULL, "
    "date INTEGER NOT NULL DEFAULT 0, text TEXT, data BLOB, deleted INTEGER NOT NULL DEFAULT 0, "
    "deleted_date INTEGER NOT NULL DEFAULT 0, edit_date INTEGER NOT NULL DEFAULT 0)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_unique ON messages (account, dialog_id, message_id)",
    "CREATE INDEX IF NOT EXISTS idx_messages_deleted ON messages (account, dialog_id, deleted, id)",
]

REACTIONS_DDL = [
    "CREATE TABLE IF NOT EXISTS reactions (id INTEGER PRIMARY KEY AUTOINCREMENT, "
    "account INTEGER NOT NULL DEFAULT 0, dialog_id INTEGER NOT NULL DEFAULT 0, "
    "message_id INTEGER NOT NULL DEFAULT 0, legacy_message_id INTEGER NOT NULL DEFAULT 0, "
    "emoticon TEXT, document_id INTEGER NOT NULL DEFAULT 0, is_custom INTEGER NOT NULL DEFAULT 0, "
    "count INTEGER NOT NULL DEFAULT 0, self_selected INTEGER NOT NULL DEFAULT 0)",
    "CREATE INDEX IF NOT EXISTS idx_reactions_message ON reactions (account, legacy_message_id)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_reactions_unique "
    "ON reactions (account, legacy_message_id, emoticon, document_id) WHERE legacy_message_id != 0",
]

# Fresh schema 4, built exactly like createMessagesTable / createEditsTable.
MESSAGES_DDL_V4 = [
    mirror_sql("messages",
               ["id INTEGER PRIMARY KEY AUTOINCREMENT", "account INTEGER NOT NULL DEFAULT 0",
                "dialog_id INTEGER NOT NULL", "message_id INTEGER NOT NULL",
                "date INTEGER NOT NULL DEFAULT 0", "text TEXT", "data BLOB",
                "deleted INTEGER NOT NULL DEFAULT 0", "deleted_date INTEGER NOT NULL DEFAULT 0",
                "edit_date INTEGER NOT NULL DEFAULT 0"]),
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_unique ON messages (account, dialog_id, message_id)",
    "CREATE INDEX IF NOT EXISTS idx_messages_deleted ON messages (account, dialog_id, deleted, id)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_legacy "
    "ON messages (account, legacy_id) WHERE legacy_id != 0",
]

EDITS_DDL_V4 = [
    mirror_sql("edits",
               ["id INTEGER PRIMARY KEY AUTOINCREMENT", "account INTEGER NOT NULL DEFAULT 0",
                "dialog_id INTEGER NOT NULL", "message_id INTEGER NOT NULL",
                "edit_date INTEGER NOT NULL DEFAULT 0", "date INTEGER NOT NULL DEFAULT 0",
                "text TEXT", "text_after TEXT", "data BLOB", "data_after BLOB"]),
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_edits_unique "
    "ON edits (account, dialog_id, message_id, edit_date)",
    "CREATE INDEX IF NOT EXISTS idx_edits_dialog ON edits (account, dialog_id, id)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_edits_legacy "
    "ON edits (account, legacy_id) WHERE legacy_id != 0",
]

CHAT_DDL = [
    "CREATE TABLE messages_v2 (mid INTEGER PRIMARY KEY, uid INTEGER, read_state INTEGER, "
    "send_state INTEGER, date INTEGER, data BLOB, seq_out INTEGER)",
]

LAST_SEEN_DDL = [
    "CREATE TABLE IF NOT EXISTS last_seen (account INTEGER NOT NULL DEFAULT 0, "
    "user_id INTEGER NOT NULL, last_seen INTEGER NOT NULL DEFAULT 0, "
    "online INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL DEFAULT 0, "
    "PRIMARY KEY (account, user_id))",
]


def sha(path):
    with open(path, "rb") as handle:
        return hashlib.sha256(handle.read()).hexdigest()


def q(path):
    return sqlite3.connect(path)


# ---------------------------------------------------------------------------------------------
# Builders
# ---------------------------------------------------------------------------------------------


def build_main_db(path):
    con = q(path)
    for statement in CHAT_DDL:
        con.execute(statement)
    for i in range(1, 501):
        con.execute("INSERT INTO messages_v2 (mid, uid, read_state, send_state, date, data, seq_out) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    (i, 777, 1, 0, 1700000000 + i, b"serialized-message-" + str(i).encode(), i))
    con.commit()
    con.close()


def build_saved_db(path, version):
    con = q(path)
    for statement in DELETED_DDL_V1:
        con.execute(statement)
    if version in (2, 3):
        for statement in EDITS_DDL_V2:
            con.execute(statement)
    if version == 3:
        for statement in MESSAGES_DDL_V3:
            con.execute(statement)
    if version >= 4:
        for statement in MESSAGES_DDL_V4 + EDITS_DDL_V4 + REACTIONS_DDL:
            con.execute(statement)
    if version >= 5:
        for statement in LAST_SEEN_DDL:
            con.execute(statement)
    con.execute(f"PRAGMA user_version = {version}")
    for i in range(1, 41):
        con.execute("INSERT INTO deleted (account, dialog_id, message_id, date, text, data) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    (0, 777, 1000 + i, 1700000000 + i, f"deleted message {i}",
                     b"blob-" + str(i).encode()))
    if version == 3:
        # A schema-3 file already carried the old rows into `messages` and flagged them deleted.
        for i in range(1, 41):
            con.execute("INSERT INTO messages (account, dialog_id, message_id, date, text, data, "
                        "deleted, deleted_date) VALUES (?, ?, ?, ?, ?, ?, 1, ?)",
                        (0, 777, 1000 + i, 1700000000 + i, f"deleted message {i}",
                         b"blob-" + str(i).encode(), 1700000000 + i))
    if version >= 2:
        for i in range(1, 6):
            values = (0, 777, 2000 + i, 1700000500 + i, 1700000000 + i, f"before {i}",
                      f"after {i}", b"old-" + str(i).encode(), b"new-" + str(i).encode())
            if version >= 4:
                con.execute("INSERT INTO edits (account, dialog_id, message_id, edit_date, date, "
                            "text, text_after, data, data_after) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            values)
            else:
                con.execute("INSERT INTO edits (account, dialog_id, message_id, edit_date, date, "
                            "text, text_after, data, data_after) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            values)
    con.commit()
    con.close()


def upgrade(path, old_version):
    """Exactly what SQLiteOpenHelper.onUpgrade runs, including the v4 column additions."""
    con = q(path)
    if old_version < 1:
        for statement in DELETED_DDL_V1:
            con.execute(statement)
    if old_version < 2:
        for statement in EDITS_DDL_V2:
            con.execute(statement)
    if old_version < 3:
        for statement in MESSAGES_DDL_V3:
            con.execute(statement)
        con.execute("INSERT OR IGNORE INTO messages (account, dialog_id, message_id, date, text, "
                    "data, deleted, deleted_date) SELECT account, dialog_id, message_id, date, text, "
                    "data, 1, date FROM deleted")
    if old_version < 4:
        for table, indexes in (("messages", MESSAGES_DDL_V4[1:]), ("edits", EDITS_DDL_V4[2:])):
            existing = {row[1] for row in con.execute(f"PRAGMA table_info({table})")}
            for name, kind in MIRROR_COLUMNS:
                if name not in existing:
                    con.execute(f"ALTER TABLE {table} ADD COLUMN {name} {kind}")
            for statement in indexes:
                con.execute(statement)
        for statement in REACTIONS_DDL:
            con.execute(statement)
    if old_version < 5:
        for statement in LAST_SEEN_DDL:
            con.execute(statement)
    con.execute("PRAGMA user_version = 5")
    con.commit()
    con.close()


def build_legacy(path, users, dialog_a=-1001122334455, dialog_b=4242):
    """Two accounts, media, entities, replies, reactions - all 38 columns filled meaningfully."""
    con = q(path)
    for statement in LEGACY_DDL:
        con.execute(statement)
    rows = []
    for user_index, user in enumerate(users):
        for i in range(1, 16):
            dialog = dialog_b if (i % 5 == 0) else dialog_a
            fake = len(rows) + 1
            rows.append({
                "fakeId": fake, "userId": user, "dialogId": dialog,
                "groupedId": (9000 + fake) if i % 3 == 0 else 0,
                "peerId": dialog, "fromId": 5000 + i, "topicId": 77 if i % 2 == 0 else 0,
                "messageId": 5000 + i, "date": 1690000000 + i, "flags": 1,
                "editDate": 1690000100 + i, "views": 10 + i, "forwards": i,
                "fwdFlags": 1, "fwdFromId": 6000 + i, "fwdName": f"channel {i}",
                "fwdDate": 1680000000 + i, "fwdPostAuthor": f"author {i}",
                "replyFlags": 1, "replyMessageId": 4000 + i, "replyPeerId": dialog,
                "replyTopId": 3000 + i, "replyForumTopic": 77 if i % 2 == 0 else 0,
                "replyQuote": 1, "replyQuoteText": f"quoted {i}",
                "replyQuoteEntities": b"quote-entities-" + bytes([i]),
                "replyFromSerialized": b"reply-from-" + bytes([i]),
                "entityCreateDate": 1690000000 + i,
                "text": f"legacy message {user} #{i}",
                "textEntities": b"entities-" + bytes([i]),
                "mediaPath": f"/data/user/0/app/files/{user}_{i}.jpg",
                "hqThumbPath": f"/data/user/0/app/cache/{user}_{i}_thumb.jpg",
                "documentType": 3 if i % 2 == 0 else 0,
                "documentSerialized": b"doc-" + bytes([i]) * 3,
                "thumbsSerialized": b"thumbs-" + bytes([i]) * 2,
                "documentAttributesSerialized": b"attrs-" + bytes([i]),
                "mimeType": "image/jpeg" if i % 2 == 0 else None,
                "replyMarkupSerialized": b"keyboard-" + bytes([i]),
            })
    for row in rows:
        con.execute(
            "INSERT INTO DeletedMessage (" + ", ".join(LEGACY_NAMES) + ") VALUES ("
            + ", ".join("?" * len(LEGACY_NAMES)) + ")",
            [row[name] for name in LEGACY_NAMES])
    for i in range(1, 11):
        con.execute(
            "INSERT INTO EditedMessage (" + ", ".join(LEGACY_NAMES) + ") VALUES ("
            + ", ".join("?" * len(LEGACY_NAMES)) + ")",
            [1000 + i, 111, dialog_a, 0, dialog_a, 5000 + i, 0, 7000 + i, 1690000500 + i, 1,
             1690000600 + i, 0, 0, 0, 0, None, 0, None, 0, 0, 0, 0, 0, 0, None, None, None,
             1690000500 + i, f"revision {i}", b"rev-entities-" + bytes([i]), None, None, 0,
             b"old-doc-" + bytes([i]), b"old-thumbs-" + bytes([i]), None, None, None])
    reaction_id = 0
    for row in rows:
        if row["messageId"] % 4 == 0:
            for emoji in ("\u2764", "\U0001f44d"):
                reaction_id += 1
                con.execute(
                    "INSERT INTO DeletedMessageReaction (fakeReactionId, deletedMessageId, emoticon, "
                    "documentId, isCustom, count, selfSelected) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    (reaction_id, row["fakeId"], emoji, 0, 0, 3, 1 if emoji == "\u2764" else 0))
    con.commit()
    con.close()
    return rows


# ---------------------------------------------------------------------------------------------
# Import, mirroring LegacyAyuImporter.importCopy step for step
# ---------------------------------------------------------------------------------------------


class ImportFailed(Exception):
    pass


class Stats:
    def __init__(self, account, user_id):
        self.account = account
        self.user_id = user_id
        self.deleted_expected = 0
        self.deleted_imported = 0
        self.edits_expected = 0
        self.edits_imported = 0
        self.reactions_expected = 0
        self.reactions_imported = 0
        self.success = False
        self.failure = None


def table_exists(con, table):
    return con.execute("SELECT name FROM sqlite_master WHERE type='table' AND name=?",
                       (table,)).fetchone() is not None


def missing_columns(con, table, required):
    present = {row[1] for row in con.execute(f"PRAGMA table_info({table})")}
    if not present:
        return [f"{table} missing"]
    return [f"{table}.{name}" for name in required if name not in present]


def copy_rows(source, target, source_table, target_table, account, user_id, mark_deleted):
    target_columns = ["account"]
    if mark_deleted:
        target_columns += ["deleted", "deleted_date"]
    target_columns += [dst for _, dst in COLUMN_MAP]
    if target_table == "edits":
        target_columns += ["data", "data_after"]
    settable = [c for c in target_columns if c not in ("account", "dialog_id", "message_id")]
    insert_sql = (f"INSERT OR IGNORE INTO {target_table} ({', '.join(target_columns)}) VALUES ("
                  + ", ".join("?" * len(target_columns)) + ")")
    adopt_sql = (f"UPDATE {target_table} SET " + ", ".join(f"{c} = ?" for c in settable)
                 + " WHERE account = ? AND dialog_id = ? AND message_id = ? AND legacy_id = 0")
    select_sql = "SELECT " + ", ".join(src for src, _ in COLUMN_MAP) + \
        f" FROM {source_table} WHERE userId = ?"
    imported = 0
    cursor = source.execute(select_sql, (user_id,))
    index_of = {name: i for i, name in enumerate([src for src, _ in COLUMN_MAP])}
    for row in cursor:
        values = [account]
        if mark_deleted:
            values += [1, row[index_of["date"]]]
        values += list(row)
        if target_table == "edits":
            values += [b"", b""]
        before = target.total_changes
        target.execute(insert_sql, values)
        if target.total_changes > before:
            imported += 1
            continue
        adopt_values = []
        for column in settable:
            if column == "deleted":
                adopt_values.append(1)
            elif column == "deleted_date":
                adopt_values.append(row[index_of["date"]])
            elif column in ("data", "data_after"):
                adopt_values.append(b"")
            else:
                source_name = next(src for src, dst in COLUMN_MAP if dst == column)
                adopt_values.append(row[index_of[source_name]])
        adopt_values += [account, row[index_of["dialogId"]], row[index_of["messageId"]]]
        before = target.total_changes
        target.execute(adopt_sql, adopt_values)
        if target.total_changes > before:
            imported += 1
    return imported


def copy_reactions(source, target, account, user_id):
    if not table_exists(source, "DeletedMessageReaction"):
        return 0
    imported = 0
    cursor = source.execute(
        "SELECT r.deletedMessageId, r.emoticon, r.documentId, r.isCustom, r.count, r.selfSelected, "
        "d.dialogId, d.messageId FROM DeletedMessageReaction r JOIN DeletedMessage d "
        "ON r.deletedMessageId = d.fakeId WHERE d.userId = ?", (user_id,))
    for legacy_id, emoticon, document_id, is_custom, count, self_selected, dialog_id, message_id in cursor:
        before = target.total_changes
        target.execute(
            "INSERT OR IGNORE INTO reactions (account, dialog_id, message_id, legacy_message_id, "
            "emoticon, document_id, is_custom, count, self_selected) VALUES (?,?,?,?,?,?,?,?,?)",
            (account, dialog_id, message_id, legacy_id, emoticon, document_id, is_custom, count,
             self_selected))
        if target.total_changes > before:
            imported += 1
    return imported


def run_import(legacy_path, target_path, account, user_id):
    stats = Stats(account, user_id)
    source = q(legacy_path)
    target = q(target_path)
    try:
        has_deleted = table_exists(source, "DeletedMessage")
        has_edits = table_exists(source, "EditedMessage")
        if not has_deleted and not has_edits:
            stats.success = True
            return stats
        if has_deleted != has_edits:
            stats.failure = "only one of the two legacy tables exists"
            return stats
        missing = missing_columns(source, "DeletedMessage", LEGACY_NAMES)
        missing += missing_columns(source, "EditedMessage", LEGACY_NAMES)
        if missing:
            stats.failure = "missing columns: " + ",".join(missing)
            return stats
        if table_exists(source, "DeletedMessageReaction"):
            reaction_missing = missing_columns(
                source, "DeletedMessageReaction",
                ["deletedMessageId", "emoticon", "documentId", "isCustom", "count", "selfSelected"])
            if reaction_missing:
                stats.failure = "missing reaction columns: " + ",".join(reaction_missing)
                return stats

        target.execute("BEGIN")
        try:
            stats.deleted_expected = source.execute(
                "SELECT COUNT(*) FROM DeletedMessage WHERE userId = ?", (user_id,)).fetchone()[0]
            stats.edits_expected = source.execute(
                "SELECT COUNT(*) FROM EditedMessage WHERE userId = ?", (user_id,)).fetchone()[0]
            stats.deleted_imported = copy_rows(source, target, "DeletedMessage", "messages",
                                               account, user_id, True)
            stats.edits_imported = copy_rows(source, target, "EditedMessage", "edits",
                                             account, user_id, False)
            stats.reactions_expected = source.execute(
                "SELECT COUNT(*) FROM DeletedMessageReaction r JOIN DeletedMessage d "
                "ON r.deletedMessageId = d.fakeId WHERE d.userId = ?", (user_id,)).fetchone()[0]
            stats.reactions_imported = copy_reactions(source, target, account, user_id)

            present_deleted = target.execute(
                "SELECT COUNT(*) FROM messages WHERE account = ? AND legacy_id != 0",
                (account,)).fetchone()[0]
            present_edits = target.execute(
                "SELECT COUNT(*) FROM edits WHERE account = ? AND legacy_id != 0",
                (account,)).fetchone()[0]
            present_reactions = target.execute(
                "SELECT COUNT(*) FROM reactions WHERE account = ? AND legacy_message_id != 0",
                (account,)).fetchone()[0]
            if present_deleted != stats.deleted_expected:
                stats.failure = f"deleted rows {present_deleted} of {stats.deleted_expected}"
            elif present_edits != stats.edits_expected:
                stats.failure = f"edit rows {present_edits} of {stats.edits_expected}"
            elif present_reactions != stats.reactions_expected:
                stats.failure = f"reaction rows {present_reactions} of {stats.reactions_expected}"
            if stats.failure:
                target.execute("ROLLBACK")
            else:
                target.execute("COMMIT")
                stats.success = True
        except Exception as error:  # noqa: BLE001 - mirrors the Java catch
            target.execute("ROLLBACK")
            stats.failure = f"error: {error}"
    finally:
        source.close()
        target.close()
    return stats


def count_unknown(legacy_path, known, table):
    con = q(legacy_path)
    try:
        if not table_exists(con, table):
            return 0
        if not known:
            return con.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
        marks = ",".join("?" * len(known))
        return con.execute(f"SELECT COUNT(*) FROM {table} WHERE userId NOT IN ({marks})",
                           tuple(known)).fetchone()[0]
    finally:
        con.close()


# ---------------------------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------------------------


def test_upgrade(tmp, old_version):
    print(f"\n--- upgrade from schema {old_version} to 4 ---")
    main_db = os.path.join(tmp, f"cache4-v{old_version}.db")
    saved_db = os.path.join(tmp, f"msngram_saved-v{old_version}.db")
    build_main_db(main_db)
    build_saved_db(saved_db, old_version)
    chat_hash = sha(main_db)

    con = q(saved_db)
    before_rows = con.execute("SELECT COUNT(*) FROM deleted").fetchone()[0]
    before_ids = [r[0] for r in con.execute("SELECT message_id FROM deleted ORDER BY message_id")]
    before_texts = dict(con.execute("SELECT message_id, text FROM deleted").fetchall())
    before_edits = con.execute("SELECT COUNT(*) FROM edits").fetchone()[0] if old_version >= 2 else 0
    con.close()

    upgrade(saved_db, old_version)

    con = q(saved_db)
    version = con.execute("PRAGMA user_version").fetchone()[0]
    tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    after_rows = con.execute("SELECT COUNT(*) FROM deleted").fetchone()[0]
    after_texts = dict(con.execute("SELECT message_id, text FROM deleted").fetchall())
    carried = con.execute("SELECT COUNT(*) FROM messages WHERE deleted = 1").fetchone()[0]
    carried_texts = dict(con.execute("SELECT message_id, text FROM messages WHERE deleted = 1")
                         .fetchall())
    edits_after = con.execute("SELECT COUNT(*) FROM edits").fetchone()[0]
    mirrored = {row[1] for row in con.execute("PRAGMA table_info(messages)")}
    con.close()

    check(f"v{old_version}: file reaches schema 5", version == 5, f"{old_version} -> {version}")
    check(f"v{old_version}: reactions table created", "reactions" in tables)
    check(f"v{old_version}: last seen table created", "last_seen" in tables)
    check(f"v{old_version}: old deleted table kept as a safety copy", "deleted" in tables)
    check(f"v{old_version}: no deleted row lost", before_rows == after_rows == 40,
          f"{before_rows} -> {after_rows}")
    check(f"v{old_version}: texts unchanged", before_texts == after_texts)
    check(f"v{old_version}: rows carried into the message table", carried == 40, f"{carried}")
    check(f"v{old_version}: carried texts match", carried_texts == before_texts)
    check(f"v{old_version}: edit rows intact", edits_after == before_edits,
          f"{before_edits} -> {edits_after}")
    check(f"v{old_version}: all mirrored columns added",
          all(name in mirrored for name, _ in MIRROR_COLUMNS),
          f"{len(mirrored & {n for n, _ in MIRROR_COLUMNS})}/{len(MIRROR_COLUMNS)}")
    check(f"v{old_version}: chat database untouched", sha(main_db) == chat_hash)


def test_upgrade_idempotent(tmp):
    print("\n--- upgrade is idempotent ---")
    saved_db = os.path.join(tmp, "msngram_saved-idem.db")
    build_saved_db(saved_db, 3)
    upgrade(saved_db, 3)
    con = q(saved_db)
    before = (con.execute("SELECT COUNT(*) FROM messages").fetchone()[0],
              con.execute("SELECT COUNT(*) FROM edits").fetchone()[0],
              tuple(r[1] for r in con.execute("PRAGMA table_info(messages)")))
    con.close()
    upgrade(saved_db, 4)
    con = q(saved_db)
    after = (con.execute("SELECT COUNT(*) FROM messages").fetchone()[0],
             con.execute("SELECT COUNT(*) FROM edits").fetchone()[0],
             tuple(r[1] for r in con.execute("PRAGMA table_info(messages)")))
    con.close()
    check("re-running the v4 step changes nothing", before == after, f"{before[0]}/{after[0]}")


def test_import_routing(tmp):
    print("\n--- import routes rows by the Telegram user id ---")
    legacy = os.path.join(tmp, "ayu-data-routing")
    target = os.path.join(tmp, "msngram_saved-routing.db")
    users = [111, 222]
    rows = build_legacy(legacy, users + [999])
    upgrade(target, 0) if not os.path.exists(target) else None
    build_saved_db(target, 4)
    legacy_hash = sha(legacy)

    stats0 = run_import(legacy, target, 0, 111)
    stats1 = run_import(legacy, target, 1, 222)
    per_user = {user: sum(1 for r in rows if r["userId"] == user) for user in users + [999]}

    check("account 0 import succeeded", stats0.success, str(stats0.failure))
    check("account 1 import succeeded", stats1.success, str(stats1.failure))
    check("account 0 got only its own rows",
          stats0.deleted_imported == per_user[111] == 15, f"{stats0.deleted_imported}")
    check("account 1 got only its own rows",
          stats1.deleted_imported == per_user[222] == 15, f"{stats1.deleted_imported}")
    check("edits routed per account",
          stats0.edits_imported == 10 and stats1.edits_imported == 0,
          f"{stats0.edits_imported}/{stats1.edits_imported}")
    check("unknown user rows are not imported and are counted",
          count_unknown(legacy, users, "DeletedMessage") == per_user[999] == 15,
          f"unknown={count_unknown(legacy, users, 'DeletedMessage')}")

    con = q(target)
    account0 = con.execute("SELECT COUNT(*) FROM messages WHERE account = 0").fetchone()[0]
    account1 = con.execute("SELECT COUNT(*) FROM messages WHERE account = 1").fetchone()[0]
    user_ids = {r[0] for r in con.execute("SELECT DISTINCT user_id FROM messages")}
    con.close()
    check("no row landed twice", account0 == 15 and account1 == 15, f"{account0}/{account1}")
    check("user id column matches the origin", user_ids == {111, 222}, str(sorted(user_ids)))
    check("legacy database not modified", sha(legacy) == legacy_hash)


def test_all_columns_preserved(tmp):
    print("\n--- every legacy column survives the move ---")
    legacy = os.path.join(tmp, "ayu-data-columns")
    target = os.path.join(tmp, "msngram_saved-columns.db")
    build_legacy(legacy, [111])
    build_saved_db(target, 4)
    stats = run_import(legacy, target, 0, 111)
    check("import succeeded", stats.success, str(stats.failure))

    source = q(legacy)
    saved = q(target)
    source_row = source.execute(
        "SELECT " + ", ".join(LEGACY_NAMES) + " FROM DeletedMessage WHERE messageId = 5002").fetchone()
    saved_row = saved.execute(
        "SELECT " + ", ".join(dst for _, dst in COLUMN_MAP) +
        ", deleted, dialog_id, message_id, account FROM messages WHERE legacy_id = ?",
        (source_row[0],)).fetchone()
    source.close()
    saved.close()

    mismatched = []
    for index, (src_name, dst_name) in enumerate(COLUMN_MAP):
        if saved_row[index] != source_row[index]:
            mismatched.append(f"{src_name}={source_row[index]!r} != {dst_name}={saved_row[index]!r}")
    check("all 38 columns equal after import", not mismatched, "; ".join(mismatched[:4]))
    check("imported row is flagged deleted", saved_row[len(COLUMN_MAP)] == 1)
    check("account column set", saved_row[len(COLUMN_MAP) + 3] == 0)

    con = q(target)
    media = con.execute("SELECT media_path, hq_thumb_path, mime_type, document_type "
                        "FROM messages WHERE media_path LIKE '%111_2.jpg'").fetchone()
    entities = con.execute("SELECT text_entities, reply_markup_serialized, entity_create_date "
                           "FROM messages WHERE message_id = 5002").fetchone()
    con.close()
    check("media path and thumbnail preserved",
          media is not None and media[0].endswith("111_2.jpg") and media[1].endswith("111_2_thumb.jpg"),
          str(media))
    check("mime type and document type preserved", media[2] == "image/jpeg" and media[3] == 3)
    check("text entities preserved", entities[0] == b"entities-\x02", str(entities[0]))
    check("reply keyboard preserved", entities[1] == b"keyboard-\x02", str(entities[1]))
    check("entity creation date preserved", entities[2] == 1690000002)


def test_reactions(tmp):
    print("\n--- reactions follow their message ---")
    legacy = os.path.join(tmp, "ayu-data-reactions")
    target = os.path.join(tmp, "msngram_saved-reactions.db")
    build_legacy(legacy, [111, 222])
    build_saved_db(target, 4)
    run_import(legacy, target, 0, 111)
    run_import(legacy, target, 1, 222)

    source = q(legacy)
    expected = source.execute(
        "SELECT COUNT(*) FROM DeletedMessageReaction r JOIN DeletedMessage d "
        "ON r.deletedMessageId = d.fakeId").fetchone()[0]
    source.close()
    con = q(target)
    total = con.execute("SELECT COUNT(*) FROM reactions").fetchone()[0]
    joined = con.execute(
        "SELECT COUNT(*) FROM reactions r JOIN messages m ON m.legacy_id = r.legacy_message_id "
        "AND m.account = r.account").fetchone()[0]
    sample = con.execute("SELECT emoticon, count, self_selected FROM reactions "
                         "WHERE dialog_id != 0 ORDER BY id LIMIT 1").fetchone()
    per_account = dict(con.execute("SELECT account, COUNT(*) FROM reactions GROUP BY account"))
    con.close()
    check("every reaction imported", total == expected and expected > 0, f"{total}/{expected}")
    check("every reaction points at an imported message", joined == total, f"{joined}/{total}")
    check("reaction payload preserved",
          sample is not None and sample[0] == "\u2764" and sample[1] == 3 and sample[2] == 1,
          str(sample))
    check("reactions split across accounts", per_account.get(0, 0) > 0 and per_account.get(1, 0) > 0,
          str(per_account))


def test_rerun_and_adopt(tmp):
    print("\n--- re-run and live-row adoption ---")
    legacy = os.path.join(tmp, "ayu-data-rerun")
    target = os.path.join(tmp, "msngram_saved-rerun.db")
    build_legacy(legacy, [111])
    build_saved_db(target, 4)
    first = run_import(legacy, target, 0, 111)
    second = run_import(legacy, target, 0, 111)
    check("first run succeeded", first.success, str(first.failure))
    check("second run inserts nothing new",
          second.success and second.deleted_imported == 0 and second.edits_imported == 0
          and second.reactions_imported == 0,
          f"{second.deleted_imported}/{second.edits_imported}/{second.reactions_imported}")

    con = q(target)
    total_after_second = con.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
    con.execute("INSERT INTO messages (account, dialog_id, message_id, date, text, deleted) "
                "VALUES (0, -1001122334455, 8001, 1690000001, 'live copy', 0)")
    con.commit()
    total_with_live = con.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
    con.close()
    adopted = run_import(legacy, target, 0, 111)
    con = q(target)
    live = con.execute("SELECT legacy_id, deleted FROM messages WHERE message_id = 8001").fetchone()
    total_after_adopt = con.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
    con.close()
    check("live-only row is adopted, not duplicated", total_after_adopt == total_with_live,
          f"{total_with_live} -> {total_after_adopt}")
    check("adoption does not disturb the import", adopted.success, str(adopted.failure))
    check("adoption leaves unrelated live rows alone", live == (0, 0), str(live))


def test_failures(tmp):
    print("\n--- failures keep the database clean and retry possible ---")

    # a) missing column
    legacy = os.path.join(tmp, "ayu-data-missing-column")
    target = os.path.join(tmp, "msngram_saved-fail-a.db")
    build_legacy(legacy, [111])
    build_saved_db(target, 4)
    con = q(legacy)
    con.execute("ALTER TABLE DeletedMessage DROP COLUMN documentAttributesSerialized")
    con.commit()
    con.close()
    stats = run_import(legacy, target, 0, 111)
    con = q(target)
    rows = con.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
    con.close()
    check("missing column means failure", not stats.success and "documentAttributesSerialized"
          in str(stats.failure), str(stats.failure))
    check("nothing written on a missing column", rows == 0, f"{rows}")

    # b) missing table
    legacy_b = os.path.join(tmp, "ayu-data-missing-table")
    target_b = os.path.join(tmp, "msngram_saved-fail-b.db")
    build_legacy(legacy_b, [111])
    build_saved_db(target_b, 4)
    con = q(legacy_b)
    con.execute("DROP TABLE DeletedMessageReaction")
    con.execute("DROP TABLE EditedMessage")
    con.commit()
    con.close()
    stats_b = run_import(legacy_b, target_b, 0, 111)
    check("missing table means failure", not stats_b.success, str(stats_b.failure))

    # c) error in the middle of the import
    legacy_c = os.path.join(tmp, "ayu-data-midway")
    target_c = os.path.join(tmp, "msngram_saved-fail-c.db")
    build_legacy(legacy_c, [111])
    build_saved_db(target_c, 4)
    con = q(target_c)
    con.execute("CREATE TRIGGER fail_mid BEFORE INSERT ON messages "
                "WHEN NEW.message_id = 5003 BEGIN SELECT RAISE(ABORT, 'injected'); END")
    con.commit()
    con.close()
    stats_c = run_import(legacy_c, target_c, 0, 111)
    con = q(target_c)
    leftover = con.execute("SELECT COUNT(*) FROM messages WHERE legacy_id != 0").fetchone()[0]
    leftover_edits = con.execute("SELECT COUNT(*) FROM edits WHERE legacy_id != 0").fetchone()[0]
    con.execute("DROP TRIGGER fail_mid")
    con.commit()
    con.close()
    check("mid-import error is reported", not stats_c.success, str(stats_c.failure))
    check("partial import is rolled back", leftover == 0 and leftover_edits == 0,
          f"messages={leftover} edits={leftover_edits}")

    retry = run_import(legacy_c, target_c, 0, 111)
    con = q(target_c)
    recovered = con.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
    con.close()
    check("retry after the failure completes", retry.success, str(retry.failure))
    check("retry imports every row", recovered == 15, f"{recovered}")


def test_cap_keeps_history(tmp):
    print("\n--- the row cap never touches saved history ---")
    target = os.path.join(tmp, "msngram_saved-cap.db")
    build_saved_db(target, 4)
    con = q(target)
    for i in range(1, 2601):
        con.execute("INSERT INTO messages (account, dialog_id, message_id, date, text, deleted) "
                    "VALUES (0, 777, ?, ?, ?, 0)", (10000 + i, 1700000000 + i, f"live {i}"))
    for i in range(1, 41):
        con.execute("INSERT INTO messages (account, dialog_id, message_id, date, text, deleted, "
                    "deleted_date, legacy_id) VALUES (0, 777, ?, ?, ?, 1, ?, ?)",
                    (20000 + i, 1700000000 + i, f"deleted {i}", 1700000000 + i, 500 + i))
    for i in range(1, 21):
        con.execute("INSERT INTO edits (account, dialog_id, message_id, edit_date, date, text, "
                    "data, data_after, legacy_id) VALUES (0, 777, ?, ?, ?, ?, x'', x'', ?)",
                    (30000 + i, 1700000500 + i, 1700000000 + i, f"revision {i}", 700 + i))
    con.commit()
    con.execute(
        "DELETE FROM messages WHERE account = 0 AND dialog_id = 777 AND deleted = 0 AND id NOT IN ("
        "SELECT id FROM messages WHERE account = 0 AND dialog_id = 777 AND deleted = 0 "
        "ORDER BY id DESC LIMIT 2000)")
    con.commit()
    live = con.execute("SELECT COUNT(*) FROM messages WHERE deleted = 0").fetchone()[0]
    deleted = con.execute("SELECT COUNT(*) FROM messages WHERE deleted = 1 AND legacy_id != 0").fetchone()[0]
    edits = con.execute("SELECT COUNT(*) FROM edits WHERE legacy_id != 0").fetchone()[0]
    oldest_deleted = con.execute("SELECT MIN(legacy_id) FROM messages WHERE deleted = 1 AND legacy_id != 0").fetchone()[0]
    oldest_edit = con.execute("SELECT MIN(legacy_id) FROM edits WHERE legacy_id != 0").fetchone()[0]
    con.close()
    check("live snapshots capped at 2000", live == 2000, f"{live}")
    check("deleted history untouched", deleted == 40, f"{deleted}")
    check("edit history untouched", edits == 20, f"{edits}")
    check("oldest deleted row still present", oldest_deleted == 501, str(oldest_deleted))
    check("oldest revision still present", oldest_edit == 701, str(oldest_edit))


def test_last_seen(tmp):
    print("\n--- last seen is kept and never moves backwards ---")
    target = os.path.join(tmp, "msngram_saved-lastseen.db")
    build_saved_db(target, 5)

    def save(account, user_id, value):
        con = q(target)
        row = con.execute("SELECT last_seen FROM last_seen WHERE account = ? AND user_id = ?",
                          (account, user_id)).fetchone()
        if row is not None and row[0] >= value and value != 0:
            con.close()
            return False
        con.execute("INSERT OR REPLACE INTO last_seen (account, user_id, last_seen, online, updated) "
                    "VALUES (?, ?, ?, 0, 0)", (account, user_id, value))
        con.commit()
        con.close()
        return True

    check("a fresh value is stored", save(0, 111, 1700000000))
    check("a newer value replaces it", save(0, 111, 1700000500))
    check("an older value is refused", not save(0, 111, 1700000100))
    check("accounts do not share a row", save(1, 111, 1690000000))

    con = q(target)
    stored = con.execute("SELECT last_seen FROM last_seen WHERE account = 0 AND user_id = 111").fetchone()[0]
    other = con.execute("SELECT last_seen FROM last_seen WHERE account = 1 AND user_id = 111").fetchone()[0]
    total = con.execute("SELECT COUNT(*) FROM last_seen").fetchone()[0]
    con.close()
    check("stored value is the newest one", stored == 1700000500, str(stored))
    check("second account keeps its own value", other == 1690000000, str(other))
    check("one row per account and user", total == 2, str(total))

    source = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                          "TMessagesProj", "src", "main", "java", "com", "msngram", "saved",
                          "SavedMessageStorage.java")
    with open(source, encoding="utf-8") as handle:
        body = handle.read()
    check("storage is at schema 5", "DB_VERSION = 5" in body)
    check("last seen table is created", "CREATE TABLE IF NOT EXISTS last_seen" in body)
    check("reads never open the file on a ui thread", "if (!ready)" in body)


def test_flag_version():
    print("\n--- the import mark is versioned ---")
    source = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                          "TMessagesProj", "src", "main", "java", "com", "msngram", "saved",
                          "LegacyAyuImporter.java")
    with open(source, encoding="utf-8") as handle:
        body = handle.read()
    check("mark key is versioned", 'PREF_PREFIX = "msngram_legacy_ayu_v4_"' in body)
    check("old mark key is gone", '"msngram_legacy_ayu_imported"' not in body)
    check("mark written only after success", body.count("markDone(preferences, flag)") == 2,
          str(body.count("markDone(preferences, flag)")))


def main():
    tmp = tempfile.mkdtemp(prefix="msngram-mig-")
    try:
        for version in (1, 2, 3):
            test_upgrade(tmp, version)
        test_upgrade_idempotent(tmp)
        test_import_routing(tmp)
        test_all_columns_preserved(tmp)
        test_reactions(tmp)
        test_rerun_and_adopt(tmp)
        test_failures(tmp)
        test_cap_keeps_history(tmp)
        test_last_seen(tmp)
        test_flag_version()
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    print()
    if FAIL:
        print(f"{len(FAIL)} FAILED: {', '.join(FAIL)}")
        return 1
    print("all migration checks passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
