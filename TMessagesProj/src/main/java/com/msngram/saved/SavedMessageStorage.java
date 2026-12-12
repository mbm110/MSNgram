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
    public static final int DB_VERSION = 1;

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
        public String text;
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
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Additive only. Nothing is ever dropped and no existing row is rewritten, so saved
        // messages written by an older build survive the upgrade untouched.
        if (oldVersion < 1) {
            createDeletedTable(db);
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

    // --- writing ---------------------------------------------------------------------------

    public static void saveDeleted(int account, MessageObject object) {
        if (object == null || object.messageOwner == null) {
            return;
        }
        saveDeleted(account, object.messageOwner);
    }

    public static void saveDeleted(final int account, final TLRPC.Message message) {
        if (message == null || message.id <= 0) {
            return;
        }
        final long dialogId = MessageObject.getDialogId(message);
        if (dialogId == 0) {
            return;
        }
        final String text = message.message == null ? "" : message.message;
        final int date = message.date;
        final byte[] blob;
        try {
            SerializedData data = new SerializedData();
            message.serializeToStream(data);
            blob = data.toByteArray();
            data.cleanup();
        } catch (Throwable t) {
            Log.e(TAG, "cannot serialize message", t);
            return;
        }
        final int messageId = message.id;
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
                long row = db.insertWithOnConflict("deleted", null, values, SQLiteDatabase.CONFLICT_IGNORE);
                if (row != -1) {
                    trimDialog(db, account, dialogId);
                }
            } catch (Throwable t) {
                Log.e(TAG, "cannot save deleted message", t);
            }
        });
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
        String selection = "account = ?";
        ArrayList<String> args = new ArrayList<>();
        args.add(String.valueOf(account));
        if (dialogId != 0) {
            selection += " AND dialog_id = ?";
            args.add(String.valueOf(dialogId));
        }
        try (Cursor cursor = getInstance().getReadableDatabase().query("deleted",
                new String[]{"id", "account", "dialog_id", "message_id", "date", "text", "data"},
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
                result.add(entry);
            }
        } catch (Throwable t) {
            Log.e(TAG, "cannot read deleted messages", t);
        }
        return result;
    }

    public static int countDeleted(int account, long dialogId) {
        String sql = dialogId == 0
                ? "SELECT COUNT(*) FROM deleted WHERE account = ?"
                : "SELECT COUNT(*) FROM deleted WHERE account = ? AND dialog_id = ?";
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
