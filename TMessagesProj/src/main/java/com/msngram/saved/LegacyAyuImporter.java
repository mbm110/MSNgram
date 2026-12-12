package com.msngram.saved;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.util.Log;

import org.telegram.messenger.UserConfig;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;

/**
 * Brings the saved history of the previous MSNgram build (an AyuGram-derived build that kept
 * deleted messages, edit revisions and their reactions in a Room database called {@code ayu-data})
 * into the database used now.
 *
 * Rules this class keeps:
 * - the real file is never opened, moved or deleted: the database and its WAL sidecars are copied
 *   to the cache directory and only the copy is read;
 * - every row is attached to the account whose Telegram user id it carries, never to whatever
 *   account happens to be active, and rows with an unknown id are left alone and counted;
 * - all 38 columns of the legacy row are copied, so media paths, text entities, sender, topic,
 *   reply, grouped id, document and thumbnail data, reply markup and creation time survive;
 * - the "done" mark is only written when both tables and the reactions match the source row for
 *   row; a missing table, a missing column or any row-level error leaves it unset so the next
 *   launch tries again.
 */
public final class LegacyAyuImporter {

    private static final String TAG = "MSNgramSaved";
    private static final String LEGACY_DB = "ayu-data";

    /**
     * Versioned on purpose: an earlier build wrote {@code msngram_legacy_ayu_imported_<account>}
     * after a partial import, and those rows must be imported again in full, so the old key is
     * simply ignored from now on.
     */
    private static final String PREF_PREFIX = "msngram_legacy_ayu_v4_";

    private static final String DELETED_TABLE = "DeletedMessage";
    private static final String EDITED_TABLE = "EditedMessage";
    private static final String REACTION_TABLE = "DeletedMessageReaction";

    /** legacy column -> column in msngram_saved.db, in the order they are read and bound. */
    private static final String[][] COLUMNS = {
            {"fakeId", "legacy_id"},
            {"userId", "user_id"},
            {"dialogId", "dialog_id"},
            {"groupedId", "grouped_id"},
            {"peerId", "peer_id"},
            {"fromId", "from_id"},
            {"topicId", "topic_id"},
            {"messageId", "message_id"},
            {"date", "date"},
            {"flags", "flags"},
            {"editDate", "edit_date"},
            {"views", "views"},
            {"forwards", "forwards"},
            {"fwdFlags", "fwd_flags"},
            {"fwdFromId", "fwd_from_id"},
            {"fwdName", "fwd_name"},
            {"fwdDate", "fwd_date"},
            {"fwdPostAuthor", "fwd_post_author"},
            {"replyFlags", "reply_flags"},
            {"replyMessageId", "reply_message_id"},
            {"replyPeerId", "reply_peer_id"},
            {"replyTopId", "reply_top_id"},
            {"replyForumTopic", "reply_forum_topic"},
            {"replyQuote", "reply_quote"},
            {"replyQuoteText", "reply_quote_text"},
            {"replyQuoteEntities", "reply_quote_entities"},
            {"replyFromSerialized", "reply_from_serialized"},
            {"entityCreateDate", "entity_create_date"},
            {"text", "text"},
            {"textEntities", "text_entities"},
            {"mediaPath", "media_path"},
            {"hqThumbPath", "hq_thumb_path"},
            {"documentType", "document_type"},
            {"documentSerialized", "document_serialized"},
            {"thumbsSerialized", "thumbs_serialized"},
            {"documentAttributesSerialized", "document_attributes_serialized"},
            {"mimeType", "mime_type"},
            {"replyMarkupSerialized", "reply_markup_serialized"},
    };

    private static final String[] REACTION_COLUMNS = {
            "deletedMessageId", "emoticon", "documentId", "isCustom", "count", "selfSelected"
    };

    private LegacyAyuImporter() {
    }

    /** One account's result, so the caller can log or show exactly what happened. */
    public static class Stats {
        public int account;
        public long userId;
        public int deletedExpected;
        public int deletedImported;
        public int editsExpected;
        public int editsImported;
        public int reactionsExpected;
        public int reactionsImported;
        public boolean success;
        public String failure;
    }

    /** Imports every activated account; each account is keyed by its Telegram user id. */
    public static void importIfNeeded(Context context) {
        int count = UserConfig.getActivatedAccountsCount();
        for (int account = 0; account < count; account++) {
            importIfNeeded(context, account);
        }
    }

    public static Stats importIfNeeded(Context context, int account) {
        Stats stats = new Stats();
        stats.account = account;
        if (context == null || account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            stats.failure = "bad account";
            return stats;
        }
        stats.userId = UserConfig.getInstance(account).getClientUserId();
        if (stats.userId == 0) {
            stats.failure = "account not logged in";
            return stats;
        }
        SharedPreferences preferences = android.preference.PreferenceManager.getDefaultSharedPreferences(context);
        final String flag = PREF_PREFIX + account + "_" + stats.userId;
        if (preferences.getBoolean(flag, false)) {
            stats.success = true;
            return stats;
        }
        File legacy = context.getDatabasePath(LEGACY_DB);
        if (!legacy.exists() || legacy.length() == 0) {
            markDone(preferences, flag);
            stats.success = true;
            return stats;
        }
        File copy = copyForReading(context, legacy);
        if (copy == null) {
            stats.failure = "cannot copy the legacy database";
            return stats;
        }
        try {
            importCopy(copy, account, stats);
        } finally {
            deleteCopy(copy);
        }
        if (stats.success) {
            markDone(preferences, flag);
        } else {
            Log.e(TAG, "legacy import for account " + account + " failed: " + stats.failure);
        }
        return stats;
    }

    /** Rows whose user id belongs to no activated account: kept out of every account, only counted. */
    public static String describeUnknownRows(Context context) {
        if (context == null) {
            return "";
        }
        File legacy = context.getDatabasePath(LEGACY_DB);
        if (!legacy.exists() || legacy.length() == 0) {
            return "";
        }
        File copy = copyForReading(context, legacy);
        if (copy == null) {
            return "";
        }
        SQLiteDatabase source = null;
        try {
            source = SQLiteDatabase.openDatabase(copy.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            LinkedHashSet<Long> known = new LinkedHashSet<>();
            int count = UserConfig.getActivatedAccountsCount();
            for (int account = 0; account < count; account++) {
                long id = UserConfig.getInstance(account).getClientUserId();
                if (id != 0) {
                    known.add(id);
                }
            }
            int unknownDeleted = countUnknown(source, DELETED_TABLE, known);
            int unknownEdits = countUnknown(source, EDITED_TABLE, known);
            return "unknown rows: deleted=" + unknownDeleted + " edits=" + unknownEdits;
        } catch (Throwable t) {
            Log.e(TAG, "cannot count unknown legacy rows", t);
            return "";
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

    private static int countUnknown(SQLiteDatabase source, String table, LinkedHashSet<Long> known) {
        if (!tableExists(source, table)) {
            return 0;
        }
        String sql = "SELECT COUNT(*) FROM " + table
                + (known.isEmpty() ? "" : " WHERE userId NOT IN " + joinIds(known));
        try (Cursor cursor = source.rawQuery(sql, null)) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String joinIds(LinkedHashSet<Long> ids) {
        StringBuilder builder = new StringBuilder("(");
        boolean first = true;
        for (Long id : ids) {
            if (!first) {
                builder.append(',');
            }
            builder.append(id);
            first = false;
        }
        return builder.append(')').toString();
    }

    private static void markDone(SharedPreferences preferences, String flag) {
        preferences.edit().putBoolean(flag, true).apply();
    }

    /**
     * Room keeps its database in WAL mode, so the file cannot be read in place without the
     * -wal/-shm sidecars, and opening it read-write would disturb the real data. The whole trio is
     * copied to the cache directory and only the copy is opened.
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

    private static void importCopy(File copy, int account, Stats stats) {
        SQLiteDatabase source = null;
        try {
            source = SQLiteDatabase.openDatabase(copy.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            boolean hasDeleted = tableExists(source, DELETED_TABLE);
            boolean hasEdits = tableExists(source, EDITED_TABLE);
            if (!hasDeleted && !hasEdits) {
                // Nothing was ever saved by the previous build; nothing to carry over.
                stats.success = true;
                return;
            }
            if (hasDeleted != hasEdits) {
                stats.failure = "only one of the two legacy tables exists";
                return;
            }
            ArrayList<String> missing = missingColumns(source, DELETED_TABLE, COLUMNS);
            missing.addAll(missingColumns(source, EDITED_TABLE, COLUMNS));
            if (!missing.isEmpty()) {
                stats.failure = "missing columns: " + missing;
                return;
            }
            if (tableExists(source, REACTION_TABLE)) {
                ArrayList<String> missingReaction = missingColumns(source, REACTION_TABLE, REACTION_COLUMNS);
                if (!missingReaction.isEmpty()) {
                    stats.failure = "missing reaction columns: " + missingReaction;
                    return;
                }
            }

            SQLiteDatabase target = SavedMessageStorage.getInstance().getWritableDatabase();
            target.beginTransaction();
            boolean committed = false;
            try {
                stats.deletedExpected = countInSource(source, DELETED_TABLE, stats.userId);
                stats.editsExpected = countInSource(source, EDITED_TABLE, stats.userId);
                stats.deletedImported = copyRows(source, DELETED_TABLE, target, "messages", account,
                        stats.userId, true);
                stats.editsImported = copyRows(source, EDITED_TABLE, target, "edits", account,
                        stats.userId, false);
                stats.reactionsExpected = countReactions(source, stats.userId);
                stats.reactionsImported = copyReactions(source, target, account, stats.userId);

                int presentDeleted = countImported(target, "messages", account);
                int presentEdits = countImported(target, "edits", account);
                int presentReactions = countImportedReactions(target, account);
                if (presentDeleted != stats.deletedExpected) {
                    stats.failure = "deleted rows " + presentDeleted + " of " + stats.deletedExpected;
                } else if (presentEdits != stats.editsExpected) {
                    stats.failure = "edit rows " + presentEdits + " of " + stats.editsExpected;
                } else if (presentReactions != stats.reactionsExpected) {
                    stats.failure = "reaction rows " + presentReactions + " of " + stats.reactionsExpected;
                } else {
                    target.setTransactionSuccessful();
                    committed = true;
                    stats.success = true;
                    Log.i(TAG, "legacy import account=" + account + " user=" + stats.userId
                            + " deleted=" + stats.deletedImported + "/" + stats.deletedExpected
                            + " edits=" + stats.editsImported + "/" + stats.editsExpected
                            + " reactions=" + stats.reactionsImported + "/" + stats.reactionsExpected);
                }
            } finally {
                if (target.inTransaction()) {
                    // Rolls back unless setTransactionSuccessful above: a partial import never
                    // lands, so the retry starts from a known state.
                    target.endTransaction();
                }
            }
            if (!committed && stats.failure == null) {
                stats.failure = "transaction rolled back";
            }
        } catch (Throwable t) {
            Log.e(TAG, "legacy import failed", t);
            stats.failure = String.valueOf(t);
        } finally {
            if (source != null) {
                try {
                    source.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static int countInSource(SQLiteDatabase source, String table, long userId) {
        try (Cursor cursor = source.rawQuery("SELECT COUNT(*) FROM " + table + " WHERE userId = ?",
                new String[]{String.valueOf(userId)})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    private static int countReactions(SQLiteDatabase source, long userId) {
        if (!tableExists(source, REACTION_TABLE)) {
            return 0;
        }
        String sql = "SELECT COUNT(*) FROM " + REACTION_TABLE + " r JOIN " + DELETED_TABLE
                + " d ON r.deletedMessageId = d.fakeId WHERE d.userId = ?";
        try (Cursor cursor = source.rawQuery(sql, new String[]{String.valueOf(userId)})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } catch (Throwable t) {
            Log.e(TAG, "cannot count reactions", t);
            return -1;
        }
    }

    private static int countImported(SQLiteDatabase target, String table, int account) {
        try (Cursor cursor = target.rawQuery(
                "SELECT COUNT(*) FROM " + table + " WHERE account = ? AND legacy_id != 0",
                new String[]{String.valueOf(account)})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    private static int countImportedReactions(SQLiteDatabase target, int account) {
        try (Cursor cursor = target.rawQuery(
                "SELECT COUNT(*) FROM reactions WHERE account = ? AND legacy_message_id != 0",
                new String[]{String.valueOf(account)})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    /**
     * Copies every matching row with all its columns. Duplicates are ignored against the
     * (account, legacy_id) index, so a retry after a failure converges instead of doubling
     * anything.
     *
     * A row can already exist because the new build captured the same message live; such a row is
     * adopted (the legacy columns are written onto it and it is flagged as deleted) instead of
     * being skipped, otherwise the row-for-row verification would never pass.
     */
    private static int copyRows(SQLiteDatabase source, String sourceTable, SQLiteDatabase target,
                                String targetTable, int account, long userId, boolean markDeleted) {
        String[] targetColumns = new String[COLUMNS.length + (markDeleted ? 3 : 1)
                + ("edits".equals(targetTable) ? 2 : 0)];
        StringBuilder columnList = new StringBuilder();
        StringBuilder slots = new StringBuilder();
        StringBuilder setClause = new StringBuilder();
        int index = 0;
        targetColumns[index++] = "account";
        if (markDeleted) {
            targetColumns[index++] = "deleted";
            targetColumns[index++] = "deleted_date";
        }
        for (String[] column : COLUMNS) {
            targetColumns[index++] = column[1];
        }
        if ("edits".equals(targetTable)) {
            // Databases created before schema 4 declare these NOT NULL; an imported revision has no
            // serialized message blob, so an empty one is written instead of failing the insert.
            targetColumns[index++] = "data";
            targetColumns[index] = "data_after";
        }
        for (String column : targetColumns) {
            if (columnList.length() > 0) {
                columnList.append(", ");
                slots.append(", ");
            }
            columnList.append(column);
            slots.append('?');
            if (!"account".equals(column) && !"dialog_id".equals(column) && !"message_id".equals(column)) {
                if (setClause.length() > 0) {
                    setClause.append(", ");
                }
                setClause.append(column).append(" = ?");
            }
        }
        SQLiteStatement insert = target.compileStatement(
                "INSERT OR IGNORE INTO " + targetTable + " (" + columnList + ") VALUES (" + slots + ")");
        SQLiteStatement adopt = target.compileStatement(
                "UPDATE " + targetTable + " SET " + setClause
                        + " WHERE account = ? AND dialog_id = ? AND message_id = ? AND legacy_id = 0");
        String select = "SELECT " + sourceColumnsFor(COLUMNS) + " FROM " + sourceTable
                + " WHERE userId = ?";
        int imported = 0;
        try (Cursor cursor = source.rawQuery(select, new String[]{String.valueOf(userId)})) {
            int dateIndex = cursor.getColumnIndex("date");
            while (cursor.moveToNext()) {
                long date = dateIndex >= 0 ? cursor.getLong(dateIndex) : 0;
                bindRow(insert, cursor, account, date, markDeleted, targetColumns);
                if (insert.executeInsert() != -1) {
                    imported++;
                    continue;
                }
                bindAdopt(adopt, cursor, account, date, markDeleted, targetColumns);
                if (adopt.executeUpdateDelete() > 0) {
                    imported++;
                }
            }
        } finally {
            insert.close();
            adopt.close();
        }
        return imported;
    }

    private static String sourceColumnsFor(String[][] columns) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append(columns[i][0]);
        }
        return builder.toString();
    }

    /** Binds one row for the INSERT: account, optional deleted flags, then the 38 copied columns. */
    private static void bindRow(SQLiteStatement statement, Cursor cursor, int account, long date,
                                boolean markDeleted, String[] targetColumns) {
        statement.clearBindings();
        int slot = 1;
        statement.bindLong(slot++, account);
        if (markDeleted) {
            statement.bindLong(slot++, 1);
            statement.bindLong(slot++, date);
        }
        for (int i = 0; i < COLUMNS.length; i++) {
            bindValue(statement, slot++, cursor, i);
        }
        for (int i = COLUMNS.length; i < targetColumns.length; i++) {
            statement.bindBlob(slot++, new byte[0]);
        }
    }

    /** Binds the same row for the UPDATE that adopts an existing message row. */
    private static void bindAdopt(SQLiteStatement statement, Cursor cursor, int account, long date,
                                  boolean markDeleted, String[] targetColumns) {
        statement.clearBindings();
        int slot = 1;
        long dialogId = 0;
        long messageId = 0;
        for (int i = 0; i < COLUMNS.length; i++) {
            String column = COLUMNS[i][1];
            if ("dialog_id".equals(column)) {
                dialogId = cursor.getLong(i);
            } else if ("message_id".equals(column)) {
                messageId = cursor.getLong(i);
            }
        }
        for (String column : targetColumns) {
            if ("account".equals(column) || "dialog_id".equals(column) || "message_id".equals(column)) {
                continue;
            }
            if ("deleted".equals(column)) {
                statement.bindLong(slot++, 1);
            } else if ("deleted_date".equals(column)) {
                statement.bindLong(slot++, date);
            } else if ("data".equals(column) || "data_after".equals(column)) {
                statement.bindBlob(slot++, new byte[0]);
            } else {
                bindValue(statement, slot++, cursor, columnIndex(column));
            }
        }
        statement.bindLong(slot++, account);
        statement.bindLong(slot++, dialogId);
        statement.bindLong(slot, messageId);
    }

    private static int columnIndex(String targetColumn) {
        for (int i = 0; i < COLUMNS.length; i++) {
            if (COLUMNS[i][1].equals(targetColumn)) {
                return i;
            }
        }
        return 0;
    }

    private static void bindValue(SQLiteStatement statement, int slot, Cursor cursor, int column) {
        switch (cursor.getType(column)) {
            case Cursor.FIELD_TYPE_NULL:
                statement.bindNull(slot);
                break;
            case Cursor.FIELD_TYPE_INTEGER:
                statement.bindLong(slot, cursor.getLong(column));
                break;
            case Cursor.FIELD_TYPE_FLOAT:
                statement.bindDouble(slot, cursor.getDouble(column));
                break;
            case Cursor.FIELD_TYPE_BLOB:
                statement.bindBlob(slot, cursor.getBlob(column));
                break;
            default:
                statement.bindString(slot, cursor.getString(column));
                break;
        }
    }

    private static int copyReactions(SQLiteDatabase source, SQLiteDatabase target, int account, long userId) {
        if (!tableExists(source, REACTION_TABLE)) {
            return 0;
        }
        String select = "SELECT r.deletedMessageId, r.emoticon, r.documentId, r.isCustom, r.count, "
                + "r.selfSelected, d.dialogId, d.messageId FROM " + REACTION_TABLE + " r JOIN "
                + DELETED_TABLE + " d ON r.deletedMessageId = d.fakeId WHERE d.userId = ?";
        String insert = "INSERT OR IGNORE INTO reactions (account, dialog_id, message_id, "
                + "legacy_message_id, emoticon, document_id, is_custom, count, self_selected) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        int imported = 0;
        SQLiteStatement statement = target.compileStatement(insert);
        try (Cursor cursor = source.rawQuery(select, new String[]{String.valueOf(userId)})) {
            while (cursor.moveToNext()) {
                statement.clearBindings();
                statement.bindLong(1, account);
                statement.bindLong(2, cursor.getLong(6));
                statement.bindLong(3, cursor.getLong(7));
                statement.bindLong(4, cursor.getLong(0));
                if (cursor.isNull(1)) {
                    statement.bindNull(5);
                } else {
                    statement.bindString(5, cursor.getString(1));
                }
                statement.bindLong(6, cursor.getLong(2));
                statement.bindLong(7, cursor.getLong(3));
                statement.bindLong(8, cursor.getLong(4));
                statement.bindLong(9, cursor.getLong(5));
                if (statement.executeInsert() != -1) {
                    imported++;
                }
            }
        } finally {
            statement.close();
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

    private static ArrayList<String> missingColumns(SQLiteDatabase db, String table, String[] required) {
        ArrayList<String> missing = new ArrayList<>();
        LinkedHashSet<String> present = new LinkedHashSet<>();
        try (Cursor cursor = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (cursor.moveToNext()) {
                present.add(cursor.getString(1));
            }
        } catch (Throwable t) {
            missing.add(table + " unreadable");
            return missing;
        }
        if (present.isEmpty()) {
            missing.add(table + " missing");
            return missing;
        }
        for (String column : required) {
            if (!present.contains(column)) {
                missing.add(table + "." + column);
            }
        }
        return missing;
    }

    private static ArrayList<String> missingColumns(SQLiteDatabase db, String table, String[][] required) {
        String[] names = new String[required.length];
        for (int i = 0; i < required.length; i++) {
            names[i] = required[i][0];
        }
        return missingColumns(db, table, names);
    }
}
