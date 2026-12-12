package com.msngram.saved;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import java.io.File;

/**
 * Brings the saved history of the previous MSNgram build (an AyuGram-derived build that kept
 * deleted messages and edit revisions in a Room database called {@code ayu-data}) into the
 * database used now.
 *
 * The legacy file is opened read-only and never modified, so a failed or partial import can
 * always be repeated: rows are keyed by dialog/message, and a repeated import is a no-op.
 */
public final class LegacyAyuImporter {

    private static final String TAG = "MSNgramSaved";
    private static final String LEGACY_DB = "ayu-data";
    private static final String PREF_IMPORTED = "msngram_legacy_ayu_imported";
    private static final int MAX_ROWS = 200000;

    private LegacyAyuImporter() {
    }

    public static void importIfNeeded(Context context, int account) {
        if (context == null) {
            return;
        }
        SharedPreferences preferences = android.preference.PreferenceManager.getDefaultSharedPreferences(context);
        final String flag = PREF_IMPORTED + "_" + account;
        if (preferences.getBoolean(flag, false)) {
            return;
        }
        File legacy = context.getDatabasePath(LEGACY_DB);
        if (!legacy.exists() || legacy.length() == 0) {
            preferences.edit().putBoolean(flag, true).apply();
            return;
        }
        boolean ok = importFile(context, legacy, account);
        if (ok) {
            preferences.edit().putBoolean(flag, true).apply();
        }
    }

    /**
     * Room keeps its database in WAL mode, so the file cannot be read in place without the
     * {@code -wal}/{@code -shm} sidecars, and opening it read-write would disturb the real data.
     * The whole trio is copied to the cache directory and only the copy is opened.
     */
    private static File copyForReading(Context context, File legacy) {
        File dir = new File(context.getCacheDir(), "msngram-legacy");
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        File copy = new File(dir, "ayu-data.db");
        try {
            copyFile(legacy, copy);
            for (String suffix : new String[]{"-wal", "-shm"}) {
                File sidecar = new File(legacy.getAbsolutePath() + suffix);
                if (sidecar.exists()) {
                    copyFile(sidecar, new File(copy.getAbsolutePath() + suffix));
                } else {
                    new File(copy.getAbsolutePath() + suffix).delete();
                }
            }
            return copy;
        } catch (Throwable t) {
            Log.e(TAG, "cannot copy the legacy database", t);
            return null;
        }
    }

    private static void copyFile(File from, File to) throws java.io.IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(from);
             java.io.OutputStream out = new java.io.FileOutputStream(to)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            out.flush();
        }
    }

    private static void deleteCopy(File copy) {
        if (copy == null) {
            return;
        }
        copy.delete();
        new File(copy.getAbsolutePath() + "-wal").delete();
        new File(copy.getAbsolutePath() + "-shm").delete();
    }

    private static boolean importFile(Context context, File legacy, int account) {
        SQLiteDatabase source = null;
        File copy = copyForReading(context, legacy);
        if (copy == null || !copy.exists() || copy.length() == 0) {
            Log.e(TAG, "legacy database copy unavailable");
            return false;
        }
        try {
            source = SQLiteDatabase.openDatabase(copy.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            int deleted = importDeleted(source, account);
            int edits = importEdits(source, account);
            Log.i(TAG, "legacy import: deleted=" + deleted + " edits=" + edits);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "legacy import failed", t);
            return false;
        } finally {
            if (source != null) {
                try {
                    source.close();
                } catch (Throwable ignore) {
                }
            }
            deleteCopy(copy);
        }
    }

    private static boolean hasColumn(Cursor cursor, String column) {
        for (int i = 0; i < cursor.getColumnCount(); i++) {
            if (column.equals(cursor.getColumnName(i))) {
                return true;
            }
        }
        return false;
    }

    private static int importDeleted(SQLiteDatabase source, int account) {
        int imported = 0;
        String table = null;
        for (String candidate : new String[]{"deletedmessage", "deletedMessage", "deleted_messages"}) {
            if (tableExists(source, candidate)) {
                table = candidate;
                break;
            }
        }
        if (table == null) {
            return 0;
        }
        String dialogColumn = pickColumn(source, table, "dialogId", "dialog_id");
        String messageColumn = pickColumn(source, table, "messageId", "message_id");
        if (dialogColumn == null || messageColumn == null) {
            return 0;
        }
        String dateColumn = pickColumn(source, table, "date");
        String textColumn = pickColumn(source, table, "text");
        String sql = "SELECT " + dialogColumn + ", " + messageColumn +
                (dateColumn != null ? ", " + dateColumn : ", 0") +
                (textColumn != null ? ", " + textColumn : ", ''") +
                " FROM " + table + " ORDER BY " + messageColumn + " DESC LIMIT " + MAX_ROWS;
        SQLiteDatabase target = SavedMessageStorage.getInstance().getWritableDatabase();
        target.beginTransaction();
        try (Cursor cursor = source.rawQuery(sql, null)) {
            while (cursor.moveToNext()) {
                long dialogId = cursor.getLong(0);
                int messageId = cursor.getInt(1);
                int date = cursor.getInt(2);
                String text = cursor.getString(3);
                ContentValues values = new ContentValues();
                values.put("account", account);
                values.put("dialog_id", dialogId);
                values.put("message_id", messageId);
                values.put("date", date);
                values.put("text", text);
                values.put("deleted", 1);
                values.put("deleted_date", date);
                if (target.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1) {
                    imported++;
                }
            }
            target.setTransactionSuccessful();
        } catch (Throwable t) {
            Log.e(TAG, "legacy deleted import failed", t);
        } finally {
            target.endTransaction();
        }
        return imported;
    }

    private static int importEdits(SQLiteDatabase source, int account) {
        int imported = 0;
        String table = null;
        for (String candidate : new String[]{"editedmessage", "editedMessage", "edited_messages"}) {
            if (tableExists(source, candidate)) {
                table = candidate;
                break;
            }
        }
        if (table == null) {
            return 0;
        }
        String dialogColumn = pickColumn(source, table, "dialogId", "dialog_id");
        String messageColumn = pickColumn(source, table, "messageId", "message_id");
        if (dialogColumn == null || messageColumn == null) {
            return 0;
        }
        String dateColumn = pickColumn(source, table, "date");
        String editDateColumn = pickColumn(source, table, "editDate", "edit_date");
        String textColumn = pickColumn(source, table, "text");
        String sql = "SELECT " + dialogColumn + ", " + messageColumn +
                (dateColumn != null ? ", " + dateColumn : ", 0") +
                (editDateColumn != null ? ", " + editDateColumn : ", 0") +
                (textColumn != null ? ", " + textColumn : ", ''") +
                " FROM " + table + " ORDER BY " + messageColumn + " DESC LIMIT " + MAX_ROWS;
        SQLiteDatabase target = SavedMessageStorage.getInstance().getWritableDatabase();
        target.beginTransaction();
        try (Cursor cursor = source.rawQuery(sql, null)) {
            while (cursor.moveToNext()) {
                long dialogId = cursor.getLong(0);
                int messageId = cursor.getInt(1);
                int date = cursor.getInt(2);
                int editDate = cursor.getInt(3);
                String text = cursor.getString(4);
                ContentValues values = new ContentValues();
                values.put("account", account);
                values.put("dialog_id", dialogId);
                values.put("message_id", messageId);
                values.put("date", date);
                values.put("edit_date", editDate);
                // The legacy database stored the revision itself, so it is the "after" text.
                values.put("text", "");
                values.put("text_after", text);
                values.put("data", new byte[0]);
                values.put("data_after", new byte[0]);
                if (target.insertWithOnConflict("edits", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1) {
                    imported++;
                }
            }
            target.setTransactionSuccessful();
        } catch (Throwable t) {
            Log.e(TAG, "legacy edits import failed", t);
        } finally {
            target.endTransaction();
        }
        return imported;
    }

    private static boolean tableExists(SQLiteDatabase db, String table) {
        try (Cursor cursor = db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
                new String[]{table})) {
            return cursor.moveToFirst();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String pickColumn(SQLiteDatabase db, String table, String... candidates) {
        try (Cursor cursor = db.rawQuery("SELECT * FROM " + table + " LIMIT 0", null)) {
            for (String candidate : candidates) {
                if (hasColumn(cursor, candidate)) {
                    return candidate;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "cannot inspect legacy table " + table, t);
        }
        return null;
    }
}
