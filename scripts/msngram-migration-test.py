#!/usr/bin/env python3
"""Non-destructive migration test for msngram_saved.db (schema 3).

Two things are proven here, always on copies, never on a real database:

1. Upgrade safety: a file left behind by an older build (version 1 or 2) opens, gains the
   new tables, and keeps every row it already had - byte-identical text and ids.
2. Legacy carry-over: the deleted-message / edit-history tables of the previous build's
   `ayu-data` database are imported into the new file, untouched on disk, and a second
   run imports nothing twice.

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


# Verbatim copies of the DDL in SavedMessageStorage.
DELETED_DDL_V1 = [
    "CREATE TABLE IF NOT EXISTS deleted (" +
    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
    "account INTEGER NOT NULL DEFAULT 0, " +
    "dialog_id INTEGER NOT NULL, " +
    "message_id INTEGER NOT NULL, " +
    "date INTEGER NOT NULL DEFAULT 0, " +
    "text TEXT, " +
    "data BLOB NOT NULL)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_deleted_unique " +
    "ON deleted (account, dialog_id, message_id)",
    "CREATE INDEX IF NOT EXISTS idx_deleted_dialog ON deleted (account, dialog_id, id)",
]

EDITS_DDL_V2 = [
    "CREATE TABLE IF NOT EXISTS edits (" +
    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
    "account INTEGER NOT NULL DEFAULT 0, " +
    "dialog_id INTEGER NOT NULL, " +
    "message_id INTEGER NOT NULL, " +
    "edit_date INTEGER NOT NULL DEFAULT 0, " +
    "date INTEGER NOT NULL DEFAULT 0, " +
    "text TEXT, " +
    "text_after TEXT, " +
    "data BLOB NOT NULL, " +
    "data_after BLOB NOT NULL)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_edits_unique " +
    "ON edits (account, dialog_id, message_id, edit_date)",
    "CREATE INDEX IF NOT EXISTS idx_edits_dialog ON edits (account, dialog_id, id)",
]

MESSAGES_DDL_V3 = [
    "CREATE TABLE IF NOT EXISTS messages (" +
    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
    "account INTEGER NOT NULL DEFAULT 0, " +
    "dialog_id INTEGER NOT NULL, " +
    "message_id INTEGER NOT NULL, " +
    "date INTEGER NOT NULL DEFAULT 0, " +
    "text TEXT, " +
    "data BLOB, " +
    "deleted INTEGER NOT NULL DEFAULT 0, " +
    "deleted_date INTEGER NOT NULL DEFAULT 0, " +
    "edit_date INTEGER NOT NULL DEFAULT 0)",
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_unique " +
    "ON messages (account, dialog_id, message_id)",
    "CREATE INDEX IF NOT EXISTS idx_messages_deleted " +
    "ON messages (account, dialog_id, deleted, id)",
]

CARRY_V2_TO_V3 = (
    "INSERT OR IGNORE INTO messages " +
    "(account, dialog_id, message_id, date, text, data, deleted, deleted_date) " +
    "SELECT account, dialog_id, message_id, date, text, data, 1, date FROM deleted"
)

CHAT_DDL = [
    "CREATE TABLE messages_v2 (" +
    "mid INTEGER PRIMARY KEY, " +
    "uid INTEGER, " +
    "read_state INTEGER, " +
    "send_state INTEGER, " +
    "date INTEGER, " +
    "data BLOB, " +
    "seq_out INTEGER)",
]


def build_main_db(path):
    con = sqlite3.connect(path)
    for statement in CHAT_DDL:
        con.execute(statement)
    for i in range(1, 501):
        con.execute("INSERT INTO messages_v2 (mid, uid, read_state, send_state, date, data, seq_out) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    (i, 777, 1, 0, 1700000000 + i, b"serialized-message-" + str(i).encode(), i))
    con.commit()
    con.close()


def build_saved_db(path, version):
    con = sqlite3.connect(path)
    for statement in DELETED_DDL_V1:
        con.execute(statement)
    if version >= 2:
        for statement in EDITS_DDL_V2:
            con.execute(statement)
    if version >= 3:
        for statement in MESSAGES_DDL_V3:
            con.execute(statement)
    con.execute(f"PRAGMA user_version = {version}")
    for i in range(1, 41):
        con.execute("INSERT INTO deleted (account, dialog_id, message_id, date, text, data) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    (0, 777, 1000 + i, 1700000000 + i, f"deleted message {i}",
                     b"blob-" + str(i).encode()))
    if version >= 2:
        for i in range(1, 6):
            con.execute("INSERT INTO edits (account, dialog_id, message_id, edit_date, date, text, "
                        "text_after, data, data_after) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        (0, 777, 2000 + i, 1700000500 + i, 1700000000 + i,
                         f"before {i}", f"after {i}", b"old-" + str(i).encode(),
                         b"new-" + str(i).encode()))
    con.commit()
    con.close()


def upgrade(path, old_version):
    """Exactly what SQLiteOpenHelper.onUpgrade runs for this oldVersion."""
    con = sqlite3.connect(path)
    if old_version < 1:
        for statement in DELETED_DDL_V1:
            con.execute(statement)
    if old_version < 2:
        for statement in EDITS_DDL_V2:
            con.execute(statement)
    if old_version < 3:
        for statement in MESSAGES_DDL_V3:
            con.execute(statement)
        con.execute(CARRY_V2_TO_V3)
    con.execute("PRAGMA user_version = 3")
    con.commit()
    con.close()


def build_legacy_ayu(path):
    """The shape Room created for ayu-data: camelCase columns, fakeId primary key."""
    con = sqlite3.connect(path)
    con.execute("CREATE TABLE deletedmessage (fakeId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                "userId INTEGER, dialogId INTEGER, messageId INTEGER, date INTEGER, text TEXT, "
                "documentType INTEGER)")
    con.execute("CREATE TABLE editedmessage (fakeId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                "userId INTEGER, dialogId INTEGER, messageId INTEGER, date INTEGER, "
                "editDate INTEGER, text TEXT)")
    for i in range(1, 26):
        con.execute("INSERT INTO deletedmessage (userId, dialogId, messageId, date, text, documentType) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    (555, -1001122334455, 5000 + i, 1690000000 + i, f"legacy deleted {i}", 0))
    for i in range(1, 11):
        con.execute("INSERT INTO editedmessage (userId, dialogId, messageId, date, editDate, text) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    (555, -1001122334455, 6000 + i, 1690001000 + i, 1690002000 + i, f"legacy edit {i}"))
    con.commit()
    con.close()


# Verbatim SQL from LegacyAyuImporter (the column list it builds at runtime).
LEGACY_DELETED_SELECT = ("SELECT dialogId, messageId, date, text FROM deletedmessage "
                         "ORDER BY messageId DESC LIMIT 200000")
LEGACY_EDITS_SELECT = ("SELECT dialogId, messageId, date, editDate, text FROM editedmessage "
                       "ORDER BY messageId DESC LIMIT 200000")


def import_legacy_deleted(source_path, target_path, account):
    src = sqlite3.connect(source_path)
    dst = sqlite3.connect(target_path)
    imported = 0
    for dialog_id, message_id, date, text in src.execute(LEGACY_DELETED_SELECT):
        cur = dst.execute(
            "INSERT OR IGNORE INTO messages (account, dialog_id, message_id, date, text, "
            "deleted, deleted_date) VALUES (?, ?, ?, ?, ?, 1, ?)",
            (account, dialog_id, message_id, date, text, date))
        imported += cur.rowcount
    dst.commit()
    src.close()
    dst.close()
    return imported


def import_legacy_edits(source_path, target_path, account):
    src = sqlite3.connect(source_path)
    dst = sqlite3.connect(target_path)
    imported = 0
    for dialog_id, message_id, date, edit_date, text in src.execute(LEGACY_EDITS_SELECT):
        cur = dst.execute(
            "INSERT OR IGNORE INTO edits (account, dialog_id, message_id, date, edit_date, text, "
            "text_after, data, data_after) VALUES (?, ?, ?, ?, ?, '', ?, x'', x'')",
            (account, dialog_id, message_id, date, edit_date, text))
        imported += cur.rowcount
    dst.commit()
    src.close()
    dst.close()
    return imported


def count(path, table):
    con = sqlite3.connect(path)
    try:
        return con.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
    finally:
        con.close()


def sha(path):
    with open(path, "rb") as handle:
        return hashlib.sha256(handle.read()).hexdigest()


def test_upgrade(tmp, old_version):
    print(f"\n--- upgrade from schema {old_version} ---")
    main_db = os.path.join(tmp, f"cache4-v{old_version}.db")
    saved_db = os.path.join(tmp, f"msngram_saved-v{old_version}.db")
    build_main_db(main_db)
    build_saved_db(saved_db, old_version)

    chat_hash = sha(main_db)
    con = sqlite3.connect(saved_db)
    before_rows = con.execute("SELECT COUNT(*) FROM deleted").fetchone()[0]
    before_ids = [r[0] for r in con.execute("SELECT message_id FROM deleted ORDER BY message_id")]
    before_texts = dict(con.execute("SELECT message_id, text FROM deleted").fetchall())
    before_edits = con.execute("SELECT COUNT(*) FROM edits").fetchone()[0] if old_version >= 2 else 0
    con.close()

    upgrade(saved_db, old_version)

    con = sqlite3.connect(saved_db)
    version = con.execute("PRAGMA user_version").fetchone()[0]
    tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    after_rows = con.execute("SELECT COUNT(*) FROM deleted").fetchone()[0]
    after_ids = [r[0] for r in con.execute("SELECT message_id FROM deleted ORDER BY message_id")]
    after_texts = dict(con.execute("SELECT message_id, text FROM deleted").fetchall())
    carried = con.execute("SELECT COUNT(*) FROM messages WHERE deleted = 1").fetchone()[0]
    carried_texts = dict(con.execute("SELECT message_id, text FROM messages WHERE deleted = 1")
                         .fetchall())
    edits_after = con.execute("SELECT COUNT(*) FROM edits").fetchone()[0]
    con.close()

    check(f"v{old_version}: file reaches schema 3", version == 3, f"{old_version} -> {version}")
    check(f"v{old_version}: message table created", "messages" in tables)
    check(f"v{old_version}: old deleted table kept as a safety copy", "deleted" in tables)
    check(f"v{old_version}: no deleted row lost", before_rows == after_rows == 40,
          f"{before_rows} -> {after_rows}")
    check(f"v{old_version}: ids unchanged", before_ids == after_ids)
    check(f"v{old_version}: texts unchanged", before_texts == after_texts)
    check(f"v{old_version}: saved rows carried into the message table", carried == 40, f"{carried}")
    check(f"v{old_version}: carried texts match", carried_texts == before_texts)
    check(f"v{old_version}: edit rows intact", edits_after == before_edits,
          f"{before_edits} -> {edits_after}")
    check(f"v{old_version}: chat database untouched", sha(main_db) == chat_hash)

    hash_before = sha(saved_db)
    con = sqlite3.connect(saved_db)
    for statement in DELETED_DDL_V1 + EDITS_DDL_V2 + MESSAGES_DDL_V3:
        con.execute(statement)
    con.commit()
    con.close()
    check(f"v{old_version}: re-running the DDL is a no-op", sha(saved_db) == hash_before)

    con = sqlite3.connect(saved_db)
    con.execute("INSERT OR IGNORE INTO messages (account, dialog_id, message_id, date, text, data, "
                "deleted, deleted_date) VALUES (0, 777, 1001, 1, 'dup', x'00', 1, 1)")
    dups = con.execute("SELECT COUNT(*) FROM messages WHERE message_id = 1001").fetchone()[0]
    con.close()
    check(f"v{old_version}: duplicate message id ignored", dups == 1, f"count={dups}")


def test_legacy_import(tmp):
    print("\n--- legacy ayu-data import ---")
    legacy = os.path.join(tmp, "ayu-data")
    target = os.path.join(tmp, "msngram_saved-import.db")
    build_legacy_ayu(legacy)
    build_saved_db(target, 3)
    legacy_hash = sha(legacy)

    first_deleted = import_legacy_deleted(legacy, target, 2)
    first_edits = import_legacy_edits(legacy, target, 2)
    check("legacy deleted rows imported", first_deleted == 25, f"{first_deleted}")
    check("legacy edit rows imported", first_edits == 10, f"{first_edits}")
    check("legacy database not modified", sha(legacy) == legacy_hash)

    second_deleted = import_legacy_deleted(legacy, target, 2)
    second_edits = import_legacy_edits(legacy, target, 2)
    check("second run imports nothing twice", second_deleted == 0 and second_edits == 0,
          f"deleted={second_deleted} edits={second_edits}")

    con = sqlite3.connect(target)
    landed = con.execute("SELECT COUNT(*) FROM messages WHERE account = 2").fetchone()[0]
    flagged = con.execute("SELECT COUNT(*) FROM messages WHERE account = 2 AND deleted = 1").fetchone()[0]
    edits = con.execute("SELECT COUNT(*) FROM edits WHERE account = 2").fetchone()[0]
    sample = con.execute("SELECT text FROM messages WHERE account = 2 ORDER BY message_id DESC LIMIT 1").fetchone()
    old_rows = con.execute("SELECT COUNT(*) FROM deleted").fetchone()[0]
    con.close()
    check("imported rows visible for the active account", landed == 25, f"{landed}")
    check("imported rows marked deleted", flagged == 25, f"{flagged}")
    check("imported edits visible", edits == 10, f"{edits}")
    check("imported text preserved", sample is not None and sample[0] == "legacy deleted 25",
          str(sample[0]) if sample else "none")
    check("already-saved rows untouched by the import", old_rows == 40, f"{old_rows}")


def main():
    tmp = tempfile.mkdtemp(prefix="msngram-mig-")
    try:
        test_upgrade(tmp, 1)
        test_upgrade(tmp, 2)
        test_legacy_import(tmp)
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
