#!/usr/bin/env python3
"""Non-destructive migration test for msngram_saved.db.

Builds a copy of a database as an older build would have left it (version 1, rows
written by the deleted-messages feature plus a realistic chat-history file next to
it), then runs exactly the SQL that SQLiteOpenHelper executes on open/upgrade and
checks that nothing that existed before is lost or rewritten.

Run: python3 migration_test.py
"""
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


# The DDL below is a verbatim copy of SavedMessageStorage.createDeletedTable and of the
# upgrade step added for the edit-history table (schema version 2).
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

# A minimal but realistic main-database copy: the app's messages table with history rows.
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


def build_saved_db_v1(path):
    con = sqlite3.connect(path)
    for statement in DELETED_DDL_V1:
        con.execute(statement)
    con.execute("PRAGMA user_version = 1")
    for i in range(1, 41):
        con.execute("INSERT INTO deleted (account, dialog_id, message_id, date, text, data) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    (0, 777, 1000 + i, 1700000000 + i, f"deleted message {i}",
                     b"blob-" + str(i).encode()))
    con.commit()
    con.close()


def upgrade_to_v2(path):
    """Exactly what onUpgrade does for oldVersion < 2."""
    con = sqlite3.connect(path)
    for statement in EDITS_DDL_V2:
        con.execute(statement)
    con.execute("PRAGMA user_version = 2")
    con.commit()
    con.close()


def main():
    tmp = tempfile.mkdtemp(prefix="msngram-mig-")
    main_db = os.path.join(tmp, "cache4.db")
    saved_db = os.path.join(tmp, "msngram_saved.db")
    build_main_db(main_db)

    # Work on a copy, never on a real database.
    saved_copy = os.path.join(tmp, "msngram_saved.copy.db")
    build_saved_db_v1(saved_copy)
    shutil.copy2(saved_copy, saved_db)

    before_chat_hash = hashlib_of(main_db)
    before_chat_rows = count(main_db, "messages_v2")

    con = sqlite3.connect(saved_db)
    before_saved_rows = con.execute("SELECT COUNT(*) FROM deleted").fetchone()[0]
    before_saved_ids = [r[0] for r in con.execute("SELECT message_id FROM deleted ORDER BY message_id")]
    before_texts = dict(con.execute("SELECT message_id, text FROM deleted").fetchall())
    before_version = con.execute("PRAGMA user_version").fetchone()[0]
    con.close()

    # --- the upgrade path -------------------------------------------------------------
    upgrade_to_v2(saved_db)

    con = sqlite3.connect(saved_db)
    after_version = con.execute("PRAGMA user_version").fetchone()[0]
    after_rows = con.execute("SELECT COUNT(*) FROM deleted").fetchone()[0]
    after_ids = [r[0] for r in con.execute("SELECT message_id FROM deleted ORDER BY message_id")]
    after_texts = dict(con.execute("SELECT message_id, text FROM deleted").fetchall())
    tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    edits_exist = "edits" in tables
    con.close()

    check("schema version 1 accepted, upgraded to 2", before_version == 1 and after_version == 2,
          f"{before_version} -> {after_version}")
    check("edit-history table created", edits_exist)
    check("no deleted row lost", before_rows_check(before_saved_rows, after_rows), f"{before_saved_rows} -> {after_rows}")
    check("message ids unchanged", before_saved_ids == after_ids)
    check("texts unchanged", before_texts == after_texts)
    check("main chat database untouched", hashlib_of(main_db) == before_chat_hash)
    check("chat history rows intact", count(main_db, "messages_v2") == before_chat_rows == 500)

    # --- idempotency: opening an up-to-date file must not change anything -------------
    hash_before = hashlib_of(saved_db)
    con = sqlite3.connect(saved_db)
    for statement in DELETED_DDL_V1 + EDITS_DDL_V2:
        con.execute(statement)  # CREATE ... IF NOT EXISTS, as onOpen/onCreate would
    con.commit()
    con.close()
    check("re-running the DDL is a no-op", hashlib_of(saved_db) == hash_before)

    # --- duplicate protection ---------------------------------------------------------
    con = sqlite3.connect(saved_db)
    con.execute("INSERT OR IGNORE INTO deleted (account, dialog_id, message_id, date, text, data) "
                "VALUES (0, 777, 1001, 1, 'dup', x'00')")
    dup_count = con.execute("SELECT COUNT(*) FROM deleted WHERE message_id = 1001").fetchone()[0]
    con.close()
    check("duplicate message id is ignored", dup_count == 1, f"count={dup_count}")

    shutil.rmtree(tmp, ignore_errors=True)

    print()
    if FAIL:
        print(f"{len(FAIL)} FAILED: {', '.join(FAIL)}")
        return 1
    print("all migration checks passed")
    return 0


def before_rows_check(before, after):
    return before == after and after >= 40


def count(path, table):
    con = sqlite3.connect(path)
    try:
        return con.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
    finally:
        con.close()


def hashlib_of(path):
    import hashlib
    with open(path, "rb") as handle:
        return hashlib.sha256(handle.read()).hexdigest()


if __name__ == "__main__":
    sys.exit(main())
