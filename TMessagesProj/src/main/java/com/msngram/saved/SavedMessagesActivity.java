package com.msngram.saved;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import tw.nekomimi.nekogram.settings.BaseNekoSettingsActivity;

/**
 * Lists the messages that were deleted on the server but kept locally.
 *
 * Opened from a chat's profile menu (that chat only) via
 * {@link #newInstance(long, String)}.
 */
public class SavedMessagesActivity extends BaseNekoSettingsActivity {

    private final ArrayList<SavedMessageStorage.Entry> entries = new ArrayList<>();
    private boolean loading = true;

    private int headerRow = -1;
    private int infoRow = -1;
    private int loadingRow = -1;
    private int emptyRow = -1;
    private final ArrayList<Integer> entryRows = new ArrayList<>();

    private long dialogId;
    private String title;

    public SavedMessagesActivity() {
        super();
    }

    public SavedMessagesActivity(long dialogId, String title) {
        super();
        this.dialogId = dialogId;
        this.title = title;
    }

    public static SavedMessagesActivity newInstance(long dialogId, String title) {
        return new SavedMessagesActivity(dialogId, title);
    }

    @Override
    public boolean onFragmentCreate() {
        return super.onFragmentCreate();
    }

    private int account() {
        return UserConfig.selectedAccount;
    }

    @Override
    protected void updateRows() {
        super.updateRows();
        headerRow = -1;
        infoRow = -1;
        loadingRow = -1;
        emptyRow = -1;
        entryRows.clear();

        headerRow = addRow();
        if (loading) {
            loadingRow = addRow();
        } else if (entries.isEmpty()) {
            emptyRow = addRow();
        } else {
            for (int i = 0; i < entries.size(); i++) {
                entryRows.add(addRow());
            }
        }
        infoRow = addRow();
    }

    private void reload() {
        loading = true;
        updateRows();
        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
        final int account = account();
        final android.content.Context appContext = org.telegram.messenger.ApplicationLoader.applicationContext;
        new Thread(() -> {
            // Pull in whatever the previous build had already saved before showing the list, so
            // the old history is never orphaned.
            LegacyAyuImporter.importIfNeeded(appContext, account);
            SavedMessageStorage.getInstance().loadDeletedAsync(account, dialogId, 500, list -> {
                entries.clear();
                entries.addAll(list);
                loading = false;
                if (getParentActivity() == null) {
                    return;
                }
                updateRows();
                if (listAdapter != null) {
                    listAdapter.notifyDataSetChanged();
                }
            });
        }, "msngram-legacy-import").start();
    }

    @Override
    public void onResume() {
        super.onResume();
        reload();
    }

    @Override
    protected String getActionBarTitle() {
        return TextUtils.isEmpty(title)
                ? LocaleController.getString(R.string.SavedDeletedMessages)
                : title;
    }

    @Override
    protected BaseListAdapter createAdapter(Context context) {
        return new ListAdapter(context);
    }

    @Override
    protected void onItemClick(View view, int position, float x, float y) {
        int index = entryRows.indexOf(position);
        if (index < 0 || index >= entries.size()) {
            return;
        }
        showMessage(entries.get(index));
    }

    private void showMessage(SavedMessageStorage.Entry entry) {
        TLRPC.Message message = SavedMessageStorage.deserialize(entry.data);
        if (message == null) {
            return;
        }
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        MessageObject object = new MessageObject(entry.account, message, false, false);
        CharSequence text = object.messageText;
        if (TextUtils.isEmpty(text)) {
            text = LocaleController.getString(R.string.SavedDeletedMessagesNoText);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, getResourceProvider());
        java.text.DateFormat dateFormat = java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT);
        int stamp = entry.deletedDate != 0 ? entry.deletedDate : entry.date;
        builder.setTitle(dateFormat.format(new java.util.Date(stamp * 1000L)));
        builder.setMessage(text);
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        showDialog(builder.create());
    }

    private class ListAdapter extends BaseListAdapter {

        public ListAdapter(Context context) {
            super(context);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, boolean payload, boolean divider) {
            switch (holder.getItemViewType()) {
                case TYPE_SHADOW:
                    holder.itemView.setBackground(Theme.getThemedDrawable(mContext, R.drawable.greydivider, Theme.key_windowBackgroundGrayShadow));
                    break;
                case TYPE_HEADER: {
                    HeaderCell cell = (HeaderCell) holder.itemView;
                    cell.setText(LocaleController.getString(R.string.SavedDeletedMessages));
                    break;
                }
                case TYPE_SETTINGS: {
                    TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                    int index = entryRows.indexOf(position);
                    if (index < 0 || index >= entries.size()) {
                        return;
                    }
                    SavedMessageStorage.Entry entry = entries.get(index);
                    String snippet = entry.text;
                    if (TextUtils.isEmpty(snippet)) {
                        snippet = LocaleController.getString(R.string.SavedDeletedMessagesNoText);
                    }
                    snippet = snippet.replace('\n', ' ');
                    if (snippet.length() > 120) {
                        snippet = snippet.substring(0, 120) + "…";
                    }
                    String when = LocaleController.getInstance().getFormatterDay()
                            .format(entry.date * 1000L);
                    cell.setTextAndValue(snippet, when, divider);
                    break;
                }
                case TYPE_INFO_PRIVACY: {
                    TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                    if (position == infoRow) {
                        cell.setText(LocaleController.getString(R.string.SavedDeletedMessagesInfo));
                    } else if (position == emptyRow) {
                        cell.setText(LocaleController.getString(R.string.SavedDeletedMessagesEmpty));
                    } else if (position == loadingRow) {
                        cell.setText(LocaleController.getString(R.string.Loading));
                    }
                    break;
                }
            }
        }

        @Override
        public int getItemViewType(int position) {
            if (position == headerRow) {
                return TYPE_HEADER;
            }
            if (position == loadingRow || position == emptyRow || position == infoRow) {
                return TYPE_INFO_PRIVACY;
            }
            return TYPE_SETTINGS;
        }
    }
}
