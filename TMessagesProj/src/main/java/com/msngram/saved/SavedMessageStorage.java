package com.msngram.saved;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Storage for messages that were deleted on the server (and, from schema version 2, for
 * previous revisions of edited messages).
 *
 * The data lives in its own SQLite file so that the main Telegram database, its schema and
 * its migration path are never touched: an upgrade of this app can only ever create or add
 * tables in this file and can never rewrite chat history.
 *
 * The serialized TLRPC.Message blob is the authoritative copy; the text column only exists so
 * that the list can be rendered without deserializing every row.
 */
public class SavedMessageStorage extends SQLiteOpenHelper {

    public static final String DB_NAME = "msngram_saved.db";
    public static final int DB_VERSION = 3;

    /** Roughly how many saved messages are kept per dialog; the oldest rows are dropped. */
    private static final int MAX_ROWS_PER_DIALOG = 2000;

    private static final String TAG = "MSNgramSaved";

    private static volatile SavedMessageStorage instance;
    private static final ExecutorService executor = Executors.newSingleThreadExecutor();

    public static class Entry {
        public long id;
        public int account;
        public long dialogId;
        public int messageId;
        public int date;
        /** Only used for deleted rows: when the deletion was observed. */
        public int deletedDate;
        public String text;
        /** Only used for edit rows: the text after the edit. */
        public String textAfter;
        public int editDate;
        public byte[] data;
    }

    public static SavedMessageStorage getInstance() {
        if (instance == null) {
            synchronized (SavedMessageStorage.class) {
                if (instance == null) {
                    instance = new SavedMessageStorage(ApplicationLoader.applicationContext);
                }
            }
        }
        return instance;
    }

    private SavedMessageStorage(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        createDeletedTable(db);
        createEditsTable(db);
        createMessagesTable(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Additive only. Nothing is ever dropped and no existing row is rewritten, so saved
        // messages written by an older build survive the upgrade untouched.
        if (oldVersion < 1) {
            createDeletedTable(db);
        }
        if (oldVersion < 2) {
            createEditsTable(db);
        }
        if (oldVersion < 3) {
            createMessagesTable(db);
            // Rows saved by schema 1/2 were captured only at deletion time; carry them into the
            // message table so the viewer keeps showing the same history, and leave the old
            // table in place as a safety copy.
            try {
                db.execSQL("INSERT OR IGNORE INTO messages " +
                        "(account, dialog_id, message_id, date, text, data, deleted, deleted_date) " +
                        "SELECT account, dialog_id, message_id, date, text, data, 1, date FROM deleted");
            } catch (Throwable t) {
                Log.e(TAG, "cannot carry saved rows into the message table", t);
            }
        }
    }

    @Override
    public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Same rule as onUpgrade: never destroy data on a downgrade.
    }

    private void createDeletedTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS deleted (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "account INTEGER NOT NULL DEFAULT 0, " +
                "dialog_id INTEGER NOT NULL, " +
                "message_id INTEGER NOT NULL, " +
                "date INTEGER NOT NULL DEFAULT 0, " +
                "text TEXT, " +
                "data BLOB NOT NULL)");
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_deleted_unique " +
                "ON deleted (account, dialog_id, message_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_deleted_dialog ON deleted (account, dialog_id, id)");
    }

    private void createEditsTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS edits (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "account INTEGER NOT NULL DEFAULT 0, " +
                "dialog_id INTEGER NOT NULL, " +
                "message_id INTEGER NOT NULL, " +
                "edit_date INTEGER NOT NULL DEFAULT 0, " +
                "date INTEGER NOT NULL DEFAULT 0, " +
                "text TEXT, " +
                "text_after TEXT, " +
                "data BLOB NOT NULL, " +
                "data_after BLOB NOT NULL)");
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_edits_unique " +
                "ON edits (account, dialog_id, message_id, edit_date)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_edits_dialog ON edits (account, dialog_id, id)");
    }

    /**
     * Every message the app sees is remembered here as soon as it arrives, so that a later
     * deletion can be resolved even when the chat was never opened in this session and the
     * message is no longer in memory.
     */
    private void createMessagesTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS messages (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "account INTEGER NOT NULL DEFAULT 0, " +
                "dialog_id INTEGER NOT NULL, " +
                "message_id INTEGER NOT NULL, " +
                "date INTEGER NOT NULL DEFAULT 0, " +
                "text TEXT, " +
                "data BLOB, " +
                "deleted INTEGER NOT NULL DEFAULT 0, " +
                "deleted_date INTEGER NOT NULL DEFAULT 0, " +
                "edit_date INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_unique " +
                "ON messages (account, dialog_id, message_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_deleted " +
                "ON messages (account, dialog_id, deleted, id)");
    }

    // --- writing ---------------------------------------------------------------------------

    public static void saveDeleted(int account, MessageObject object) {
        if (object == null || object.messageOwner == null) {
            return;
        }
        saveDeleted(account, object.messageOwner);
    }

    /** Stores a message snapshot as soon as it arrives; a later deletion only flips a flag. */
    public static void rememberMessage(final int account, final TLRPC.Message message) {
        if (message == null || message.id <= 0) {
            return;
        }
        final long dialogId = MessageObject.getDialogId(message);
        if (dialogId == 0) {
            return;
        }
        final byte[] blob = serialize(message);
        final String text = message.message == null ? "" : message.message;
        final int messageId = message.id;
        final int date = message.date;
        final int editDate = message.edit_date;
        executor.execute(() -> {
            try {
                SQLiteDatabase db = getInstance().getWritableDatabase();
                ContentValues values = new ContentValues();
                values.put("account", account);
                values.put("dialog_id", dialogId);
                values.put("message_id", messageId);
                values.put("date", date);
                values.put("text", text);
                values.put("data", blob);
                values.put("deleted", 0);
                values.put("edit_date", editDate);
                long row = db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_IGNORE);
                if (row != -1) {
                    trimMessages(db, account, dialogId);
                }
            } catch (Throwable t) {
                Log.e(TAG, "cannot remember message", t);
            }
        });
    }

    /**
     * Marks a message as deleted. The row is looked up first so that the text stored at arrival
     * time survives; when no row exists yet (message arrived in an older build, or was never
     * seen) the supplied snapshot is inserted so the deletion is still recoverable.
     */
    public static void saveDeleted(final int account, final TLRPC.Message message) {
        if (message == null || message.id <= 0) {
            return;
        }
        final long dialogId = MessageObject.getDialogId(message);
        if (dialogId == 0) {
            return;
        }
        final byte[] blob = serialize(message);
        final String text = message.message == null ? "" : message.message;
        final int messageId = message.id;
        final int date = message.date;
        final int now = (int) (System.currentTimeMillis() / 1000L);
        executor.execute(() -> {
            try {
                SQLiteDatabase db = getInstance().getWritableDatabase();
                int changed = 0;
                if (text.length() > 0 && blob != null) {
                    ContentValues fill = new ContentValues();
                    fill.put("text", text);
                    fill.put("data", blob);
                    db.update("messages", fill,
                            "account = ? AND dialog_id = ? AND message_id = ? AND (text IS NULL OR text = '')",
                            new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(messageId)});
                }
                ContentValues mark = new ContentValues();
                mark.put("deleted", 1);
                mark.put("deleted_date", now);
                changed = db.update("messages", mark, "account = ? AND dialog_id = ? AND message_id = ?",
                        new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(messageId)});
                if (changed == 0) {
                    ContentValues values = new ContentValues();
                    values.put("account", account);
                    values.put("dialog_id", dialogId);
                    values.put("message_id", messageId);
                    values.put("date", date);
                    values.put("text", text);
                    values.put("data", blob);
                    values.put("deleted", 1);
                    values.put("deleted_date", now);
                    if (db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1) {
                        trimMessages(db, account, dialogId);
                    }
                }
                getInstance().notifyDeletedChanged(dialogId);
            } catch (Throwable t) {
                Log.e(TAG, "cannot save deleted message", t);
            }
        });
    }

    private static byte[] serialize(TLRPC.Message message) {
        try {
            SerializedData data = new SerializedData();
            message.serializeToStream(data);
            byte[] blob = data.toByteArray();
            data.cleanup();
            return blob;
        } catch (Throwable t) {
            Log.e(TAG, "cannot serialize message", t);
            return null;
        }
    }

    /** Returns the text this message had when it was last seen, or null when it is unknown. */
    public static String rememberedText(int account, long dialogId, int messageId) {
        try (Cursor cursor = getInstance().getReadableDatabase().query("messages",
                new String[]{"text"}, "account = ? AND dialog_id = ? AND message_id = ?",
                new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(messageId)},
                null, null, null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        } catch (Throwable t) {
            Log.e(TAG, "cannot read remembered text", t);
            return null;
        }
    }

    private static void trimMessages(SQLiteDatabase db, int account, long dialogId) {
        try (Cursor cursor = db.rawQuery(
                "SELECT COUNT(*) FROM messages WHERE account = ? AND dialog_id = ?",
                new String[]{String.valueOf(account), String.valueOf(dialogId)})) {
            if (cursor.moveToFirst() && cursor.getLong(0) > MAX_ROWS_PER_DIALOG) {
                db.execSQL("DELETE FROM messages WHERE account = ? AND dialog_id = ? AND id NOT IN " +
                                "(SELECT id FROM messages WHERE account = ? AND dialog_id = ? " +
                                "ORDER BY id DESC LIMIT ?)",
                        new Object[]{account, dialogId, account, dialogId, MAX_ROWS_PER_DIALOG});
            }
        }
    }

    private static void trimDialog(SQLiteDatabase db, int account, long dialogId) {
        try (Cursor cursor = db.rawQuery(
                "SELECT COUNT(*) FROM deleted WHERE account = ? AND dialog_id = ?",
                new String[]{String.valueOf(account), String.valueOf(dialogId)})) {
            if (cursor.moveToFirst() && cursor.getLong(0) > MAX_ROWS_PER_DIALOG) {
                db.execSQL("DELETE FROM deleted WHERE account = ? AND dialog_id = ? AND id NOT IN " +
                                "(SELECT id FROM deleted WHERE account = ? AND dialog_id = ? " +
                                "ORDER BY id DESC LIMIT ?)",
                        new Object[]{account, dialogId, account, dialogId, MAX_ROWS_PER_DIALOG});
            }
        }
    }

    // --- reading ---------------------------------------------------------------------------
    /** Notifies listeners (the viewer screen) that the list changed. */
    public interface Listener {
        void onSavedMessagesChanged(long dialogId);
    }

    private final ArrayList<Listener> listeners = new ArrayList<>();

    public void addListener(Listener listener) {
        synchronized (listeners) {
            if (!listeners.contains(listener)) {
                listeners.add(listener);
            }
        }
    }

    public void removeListener(Listener listener) {
        synchronized (listeners) {
            listeners.remove(listener);
        }
    }

    private void notifyChanged(long dialogId) {
        notifyDeletedChanged(dialogId);
    }

    public void notifyDeletedChanged(long dialogId) {
        ArrayList<Listener> copy;
        synchronized (listeners) {
            copy = new ArrayList<>(listeners);
        }
        for (Listener listener : copy) {
            listener.onSavedMessagesChanged(dialogId);
        }
    }

    public void loadDeletedAsync(final int account, final long dialogId, final int limit, final Callback callback) {
        executor.execute(() -> {
            List<Entry> list = loadDeleted(account, dialogId, limit);
            android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
            handler.post(() -> callback.onLoaded(list));
        });
    }

    public interface Callback {
        void onLoaded(List<Entry> entries);
    }

    public static List<Entry> loadDeleted(int account, long dialogId, int limit) {
        ArrayList<Entry> result = new ArrayList<>();
        String selection = "account = ? AND deleted = 1";
        ArrayList<String> args = new ArrayList<>();
        args.add(String.valueOf(account));
        if (dialogId != 0) {
            selection += " AND dialog_id = ?";
            args.add(String.valueOf(dialogId));
        }
        try (Cursor cursor = getInstance().getReadableDatabase().query("messages",
                new String[]{"id", "account", "dialog_id", "message_id", "date", "text", "data", "deleted_date"},
                selection, args.toArray(new String[0]), null, null, "id DESC",
                limit > 0 ? String.valueOf(limit) : null)) {
            while (cursor.moveToNext()) {
                Entry entry = new Entry();
                entry.id = cursor.getLong(0);
                entry.account = cursor.getInt(1);
                entry.dialogId = cursor.getLong(2);
                entry.messageId = cursor.getInt(3);
                entry.date = cursor.getInt(4);
                entry.text = cursor.getString(5);
                entry.data = cursor.getBlob(6);
                entry.deletedDate = cursor.getInt(7);
                result.add(entry);
            }
        } catch (Throwable t) {
            Log.e(TAG, "cannot read deleted messages", t);
        }
        return result;
    }

    public static int countDeleted(int account, long dialogId) {
        String sql = dialogId == 0
                ? "SELECT COUNT(*) FROM messages WHERE account = ? AND deleted = 1"
                : "SELECT COUNT(*) FROM messages WHERE account = ? AND dialog_id = ? AND deleted = 1";
        String[] args = dialogId == 0
                ? new String[]{String.valueOf(account)}
                : new String[]{String.valueOf(account), String.valueOf(dialogId)};
        try (Cursor cursor = getInstance().getReadableDatabase().rawQuery(sql, args)) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } catch (Throwable t) {
            Log.e(TAG, "cannot count deleted messages", t);
            return 0;
        }
    }

    // --- edits -----------------------------------------------------------------------------

    /**
     * Records an edit when the previous revision is not in memory. The text stored when the
     * message first arrived is used as "before", so edit history works for chats that were never
     * opened in this session.
     */
    public static void saveEditFromStored(final int account, final long dialogId, final int messageId,
                                          final String newText, final byte[] newBlob, final int editDate) {
        if (messageId <= 0 || dialogId == 0) {
            return;
        }
        final String after = newText == null ? "" : newText;
        executor.execute(() -> {
            try {
                SQLiteDatabase db = getInstance().getWritableDatabase();
                String oldText = "";
                byte[] oldBlob = null;
                int date = 0;
                try (Cursor cursor = db.query("messages", new String[]{"text", "data", "date"},
                        "account = ? AND dialog_id = ? AND message_id = ?",
                        new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(messageId)},
                        null, null, null)) {
                    if (!cursor.moveToFirst()) {
                        return;
                    }
                    oldText = cursor.getString(0) == null ? "" : cursor.getString(0);
                    oldBlob = cursor.getBlob(1);
                    date = cursor.getInt(2);
                }
                if (!oldText.equals(after)) {
                    ContentValues values = new ContentValues();
                    values.put("account", account);
                    values.put("dialog_id", dialogId);
                    values.put("message_id", messageId);
                    values.put("date", date);
                    values.put("edit_date", editDate);
                    values.put("text", oldText);
                    values.put("text_after", after);
                    values.put("data", oldBlob != null ? oldBlob : new byte[0]);
                    values.put("data_after", newBlob != null ? newBlob : new byte[0]);
                    if (db.insertWithOnConflict("edits", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1) {
                        trimEdits(db, account, dialogId);
                    }
                }
                ContentValues current = new ContentValues();
                current.put("text", after);
                if (newBlob != null) {
                    current.put("data", newBlob);
                }
                current.put("edit_date", editDate);
                db.update("messages", current, "account = ? AND dialog_id = ? AND message_id = ?",
                        new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(messageId)});
            } catch (Throwable t) {
                Log.e(TAG, "cannot keep revision from storage", t);
            }
        });
    }

    /** Stores the previous revision of a message; the row key makes a repeated update a no-op. */
    public static void saveEdit(final int account, final long dialogId, final TLRPC.Message previous,
                                final TLRPC.Message updated) {
        if (previous == null || updated == null || updated.id <= 0) {
            return;
        }
        final String before = previous.message == null ? "" : previous.message;
        final String after = updated.message == null ? "" : updated.message;
        final byte[] blobBefore;
        final byte[] blobAfter;
        try {
            SerializedData data = new SerializedData();
            previous.serializeToStream(data);
            blobBefore = data.toByteArray();
            data.cleanup();
            SerializedData data2 = new SerializedData();
            updated.serializeToStream(data2);
            blobAfter = data2.toByteArray();
            data2.cleanup();
        } catch (Throwable t) {
            Log.e(TAG, "cannot serialize edit", t);
            return;
        }
        final int messageId = updated.id;
        final int editDate = updated.edit_date;
        final int date = previous.date;
        executor.execute(() -> {
            try {
                SQLiteDatabase db = getInstance().getWritableDatabase();
                ContentValues values = new ContentValues();
                values.put("account", account);
                values.put("dialog_id", dialogId);
                values.put("message_id", messageId);
                values.put("edit_date", editDate);
                values.put("date", date);
                values.put("text", before);
                values.put("text_after", after);
                values.put("data", blobBefore);
                values.put("data_after", blobAfter);
                long row = db.insertWithOnConflict("edits", null, values, SQLiteDatabase.CONFLICT_IGNORE);
                // Keep the remembered copy in sync, otherwise the next edit of the same message
                // would report the very first revision as "before".
                ContentValues current = new ContentValues();
                current.put("text", after);
                if (blobAfter != null) {
                    current.put("data", blobAfter);
                }
                current.put("edit_date", editDate);
                db.update("messages", current, "account = ? AND dialog_id = ? AND message_id = ?",
                        new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(messageId)});
                if (row != -1) {
                    trimEdits(db, account, dialogId);
                }
            } catch (Throwable t) {
                Log.e(TAG, "cannot save edit", t);
            }
        });
    }

    private static void trimEdits(SQLiteDatabase db, int account, long dialogId) {
        try (Cursor cursor = db.rawQuery(
                "SELECT COUNT(*) FROM edits WHERE account = ? AND dialog_id = ?",
                new String[]{String.valueOf(account), String.valueOf(dialogId)})) {
            if (cursor.moveToFirst() && cursor.getLong(0) > MAX_ROWS_PER_DIALOG) {
                db.execSQL("DELETE FROM edits WHERE account = ? AND dialog_id = ? AND id NOT IN " +
                                "(SELECT id FROM edits WHERE account = ? AND dialog_id = ? " +
                                "ORDER BY id DESC LIMIT ?)",
                        new Object[]{account, dialogId, account, dialogId, MAX_ROWS_PER_DIALOG});
            }
        }
    }

    public void loadEditsAsync(final int account, final long dialogId, final int limit, final Callback callback) {
        executor.execute(() -> {
            List<Entry> list = loadEdits(account, dialogId, limit);
            android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
            handler.post(() -> callback.onLoaded(list));
        });
    }

    public static List<Entry> loadEdits(int account, long dialogId, int limit) {
        ArrayList<Entry> result = new ArrayList<>();
        String selection = "account = ?";
        ArrayList<String> args = new ArrayList<>();
        args.add(String.valueOf(account));
        if (dialogId != 0) {
            selection += " AND dialog_id = ?";
            args.add(String.valueOf(dialogId));
        }
        try (Cursor cursor = getInstance().getReadableDatabase().query("edits",
                new String[]{"id", "account", "dialog_id", "message_id", "edit_date", "date",
                        "text", "text_after", "data"},
                selection, args.toArray(new String[0]), null, null, "id DESC",
                limit > 0 ? String.valueOf(limit) : null)) {
            while (cursor.moveToNext()) {
                Entry entry = new Entry();
                entry.id = cursor.getLong(0);
                entry.account = cursor.getInt(1);
                entry.dialogId = cursor.getLong(2);
                entry.messageId = cursor.getInt(3);
                entry.editDate = cursor.getInt(4);
                entry.date = cursor.getInt(5);
                entry.text = cursor.getString(6);
                entry.textAfter = cursor.getString(7);
                entry.data = cursor.getBlob(8);
                result.add(entry);
            }
        } catch (Throwable t) {
            Log.e(TAG, "cannot read edits", t);
        }
        return result;
    }

    public static TLRPC.Message deserialize(byte[] blob) {
        if (blob == null || blob.length < 4) {
            return null;
        }
        try {
            SerializedData data = new SerializedData(blob);
            TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
            data.cleanup();
            return message;
        } catch (Throwable t) {
            Log.e(TAG, "cannot deserialize message", t);
            return null;
        }
    }
}
