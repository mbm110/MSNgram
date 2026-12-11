package tw.nekomimi.nekogram.filters;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.LinkMovementMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import tw.nekomimi.nekogram.utils.LocaleUtil;


/**
 * 正则过滤器编辑页。
 * <p>
 * 继承 {@link BaseNekoSettingsActivity} 使用 RecyclerListView 承载内容，
 * 正则过长时整页可以滚动，而不是像之前那样被固定高度的 LinearLayout 截断。
 */
public class RegexFilterEditActivity extends BaseNekoSettingsActivity {

    private static final int done_button = 1;

    private static final int TYPE_REGEX_INPUT = 100;

    private final int filterIdx;
    private final AyuFilter.FilterModel filterModel;
    private final long targetDialogId;
    private final int chatFilterIdx;
    private final String prefillText;
    private final boolean canSelectSharedTarget;
    private boolean caseInsensitive;
    private boolean addToSharedFilters;

    private View doneButton;
    private EditTextBoldCursor regexField;

    private TextCheckCell caseInsensitiveButtonView;
    private TextCheckCell addToSharedFiltersButtonView;

    public RegexFilterEditActivity() {
        filterIdx = -1;
        filterModel = null;
        caseInsensitive = true;
        targetDialogId = 0L;
        chatFilterIdx = -1;
        prefillText = null;
        canSelectSharedTarget = false;
        addToSharedFilters = false;
    }

    public RegexFilterEditActivity(long dialogId) {
        filterIdx = -1;
        filterModel = null;
        caseInsensitive = true;
        targetDialogId = dialogId;
        chatFilterIdx = -1;
        prefillText = null;
        canSelectSharedTarget = false;
        addToSharedFilters = false;
    }

    public RegexFilterEditActivity(long dialogId, String prefillText) {
        filterIdx = -1;
        filterModel = null;
        caseInsensitive = true;
        targetDialogId = dialogId;
        chatFilterIdx = -1;
        this.prefillText = prefillText;
        canSelectSharedTarget = true; // text selection
        addToSharedFilters = false;
    }

    public RegexFilterEditActivity(long dialogId, int chatFilterIdx) {
        this.filterIdx = -1;
        this.targetDialogId = dialogId;
        this.chatFilterIdx = chatFilterIdx;
        this.filterModel = AyuFilter.getChatFiltersForDialog(dialogId).size() > chatFilterIdx && chatFilterIdx >= 0 ? AyuFilter.getChatFiltersForDialog(dialogId).get(chatFilterIdx) : null;
        this.caseInsensitive = this.filterModel == null || this.filterModel.caseInsensitive;
        this.prefillText = null;
        this.canSelectSharedTarget = false;
        this.addToSharedFilters = false;
    }

    public RegexFilterEditActivity(int filterIdx) {
        this.filterIdx = filterIdx; // use -1 to CREATE, not EDIT
        this.filterModel = AyuFilter.getRegexFilters().get(filterIdx);
        this.caseInsensitive = filterModel.caseInsensitive;
        this.targetDialogId = 0L;
        this.chatFilterIdx = -1;
        this.prefillText = null;
        this.canSelectSharedTarget = false;
        this.addToSharedFilters = false;
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public View createView(Context context) {
        boolean isEdit = (filterIdx != -1) || (chatFilterIdx != -1);
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(getString(!isEdit ? R.string.RegexFiltersAdd : R.string.RegexFiltersEdit));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == done_button) {
                    var text = editField.getText().toString();

                    if (TextUtils.isEmpty(text)) {
                        showError();
                        return;
                    }

                    try {
                        Pattern.compile(text);
                    } catch (PatternSyntaxException e) {
                        var errorText = e.getMessage();
                        if (!TextUtils.isEmpty(errorText)) {
                            errorText = errorText.replace(text, "");
                        }

                        errorTextView.setText(LocaleUtil.INSTANCE.htmlToString("<b>" + errorText + "</b>"));
                        showError();
                        return;
                    }

                    // If editing a chat-specific filter, update that entry and return.
                    if (chatFilterIdx != -1 && targetDialogId != 0L) {
                        AyuFilter.editChatFilter(targetDialogId, chatFilterIdx, text, caseInsensitive);
                    } else if (filterIdx != -1) {
                        // editing shared filter
                        AyuFilter.editFilter(filterIdx, text, caseInsensitive);
                    } else {
                        // creating a new filter (shared or chat-scoped)
                        if (targetDialogId != 0L) {
                            if (canSelectSharedTarget && addToSharedFilters) {
                                AyuFilter.addFilter(text, caseInsensitive);
                            } else {
                                AyuFilter.addChatFilter(targetDialogId, text, caseInsensitive);
                            }
                        } else {
                            AyuFilter.addFilter(text, caseInsensitive);
                        }
                    }

                    finishFragment();
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        doneButton = menu.addItemWithWidth(done_button, R.drawable.ic_ab_done, dp(56));

        return root;
    }

        editField = new EditTextBoldCursor(context);
        editField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        editField.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        editField.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        editField.setBackground(null);
        editField.setLineColors(Theme.getColor(Theme.key_windowBackgroundWhiteInputField), Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated), Theme.getColor(Theme.key_text_RedRegular));
        editField.setPadding(0, 0, 0, dp(6));
        editField.setCursorColor(Theme.getColor(Theme.key_chat_TextSelectionCursor));
        editField.setCursorSize(dp(20));
        editField.setCursorWidth(1.5f);
        editField.setHandlesColor(Theme.getColor(Theme.key_chat_TextSelectionCursor));
        editField.setHighlightColor(Theme.getColor(Theme.key_chat_inTextSelectionHighlight));
        editField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence charSequence, int i, int i1, int i2) {
            }
        });
    }

    private void clearError() {
        if (!TextUtils.isEmpty(errorMessage)) {
            errorMessage = "";
            if (listAdapter != null) {
                listAdapter.notifyItemChanged(errorInfoRow);
            }
        }
    }

    private void showError(CharSequence message) {
        errorMessage = message;
        if (listAdapter != null) {
            listAdapter.notifyItemChanged(errorInfoRow);
        }
    }

    private void onDoneClicked() {
        String text = regexDraft.toString();

        if (TextUtils.isEmpty(text)) {
            return;
        }

        try {
            Pattern.compile(text);
        } catch (PatternSyntaxException e) {
            var errorText = e.getMessage();
            if (!TextUtils.isEmpty(errorText)) {
                errorText = errorText.replace(text, "");
            }

        if (filterModel != null) {
            editField.setText(filterModel.regex);
            editField.setSelection(editField.length());
        } else if (prefillText != null) {
            editField.setText(prefillText);
            editField.setSelection(editField.length());
        }

        linearLayout.addView(editField, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 24, 24, 24, 0));

        helpTextView = new TextView(context);
        helpTextView.setFocusable(true);
        helpTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        helpTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText8));
        helpTextView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        helpTextView.setText(LocaleUtil.INSTANCE.htmlToString(getString(R.string.RegexFiltersAddDescription)));
        helpTextView.setLinksClickable(true);
        helpTextView.setMovementMethod(LinkMovementMethod.getInstance());
        linearLayout.addView(helpTextView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT, 24, 10, 24, 0));

        errorTextView = new TextView(context);
        errorTextView.setFocusable(true);
        errorTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        errorTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText8));
        errorTextView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        errorTextView.setText("");
        linearLayout.addView(errorTextView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT, 24, 10, 24, 0));

        if (!isEdit && targetDialogId != 0L && canSelectSharedTarget) {
            addToSharedFiltersButtonView = new TextCheckCell(context);
            addToSharedFiltersButtonView.setFocusable(true);
            addToSharedFiltersButtonView.setTextAndCheck(getString(R.string.RegexFiltersTextSelectionAddtoShared), addToSharedFilters, true);
            addToSharedFiltersButtonView.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite));
            addToSharedFiltersButtonView.setOnClickListener((v) -> {
                boolean checked = !addToSharedFiltersButtonView.isChecked();
                addToSharedFiltersButtonView.setChecked(checked);
                addToSharedFilters = checked;
            });
            linearLayout.addView(addToSharedFiltersButtonView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT, 24, 10, 24, 0));
        }

        caseInsensitiveButtonView = new TextCheckCell(context);
        caseInsensitiveButtonView.setFocusable(true);
        caseInsensitiveButtonView.setTextAndCheck(getString(R.string.RegexFiltersCaseInsensitive), caseInsensitive, true);
        caseInsensitiveButtonView.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite));
        caseInsensitiveButtonView.setOnClickListener((v) -> {
            boolean checked = !caseInsensitiveButtonView.isChecked();
            caseInsensitiveButtonView.setChecked(checked);
            caseInsensitive = checked;
        });
        linearLayout.addView(caseInsensitiveButtonView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT, 24, 10, 24, 0));

                finishFragment();
            });
        }).start();
    }

    @Override
    public void onResume() {
        super.onResume();
        SharedPreferences preferences = MessagesController.getGlobalMainSettings();
        boolean animations = preferences.getBoolean("view_animations", true);
        if (!animations) {
            focusRegexField();
        }
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        if (isOpen) {
            AndroidUtilities.runOnUIThread(() -> {
                if (editField != null) {
                    editField.requestFocus();
                    AndroidUtilities.showKeyboard(editField);
                }
            }, 200);
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        final ThemeDescription.ThemeDescriptionDelegate delegate = () -> {
            if (editField != null) {
                editField.setLineColors(Theme.getColor(Theme.key_windowBackgroundWhiteInputField), Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated), Theme.getColor(Theme.key_text_RedRegular));
                editField.setCursorColor(Theme.getColor(Theme.key_chat_TextSelectionCursor));
                editField.setHandlesColor(Theme.getColor(Theme.key_chat_TextSelectionCursor));
                editField.setHighlightColor(Theme.getColor(Theme.key_chat_inTextSelectionHighlight));
            }
        };

        ArrayList<ThemeDescription> themeDescriptions = new ArrayList<>();

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == TYPE_REGEX_INPUT) {
                return new RecyclerListView.Holder(createRegexInputCell(mContext));
            }
            return super.onCreateViewHolder(parent, viewType);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, boolean partial, boolean divider) {
            switch (holder.getItemViewType()) {
                case TYPE_HEADER:
                    ((HeaderCell) holder.itemView).setText(LocaleController.getString(R.string.RegexFiltersHeader));
                    break;
                case TYPE_CHECK: {
                    TextCheckCell cell = (TextCheckCell) holder.itemView;
                    cell.setTextAndCheck(LocaleController.getString(R.string.RegexFiltersCaseInsensitive), caseInsensitive, divider);
                    break;
                }
                case TYPE_INFO_PRIVACY: {
                    TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                    if (position == helpInfoRow) {
                        cell.setText(LocaleUtil.INSTANCE.htmlToString(LocaleController.getString(R.string.RegexFiltersAddDescription)));
                        cell.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText8));
                    } else if (position == errorInfoRow) {
                        cell.setText(errorMessage);
                        cell.setTextColor(Theme.getColor(Theme.key_text_RedBold));
                    }
                    break;
                }
            }
        }
    }

        themeDescriptions.add(new ThemeDescription(editField, ThemeDescription.FLAG_TEXTCOLOR, null, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        themeDescriptions.add(new ThemeDescription(editField, ThemeDescription.FLAG_HINTTEXTCOLOR, null, null, null, null, Theme.key_windowBackgroundWhiteHintText));
        themeDescriptions.add(new ThemeDescription(null, 0, null, null, null, delegate, Theme.key_windowBackgroundWhiteInputField));
        themeDescriptions.add(new ThemeDescription(null, 0, null, null, null, delegate, Theme.key_windowBackgroundWhiteInputFieldActivated));
        themeDescriptions.add(new ThemeDescription(null, 0, null, null, null, delegate, Theme.key_text_RedRegular));
        themeDescriptions.add(new ThemeDescription(null, 0, null, null, null, delegate, Theme.key_chat_TextSelectionCursor));
        themeDescriptions.add(new ThemeDescription(null, 0, null, null, null, delegate, Theme.key_chat_inTextSelectionHighlight));

            @Override
            public void afterTextChanged(Editable s) {
                regexDraft = s.toString();
                updateDoneEnabled();
                clearError();
            }
        });
        wrapper.addView(regexField, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 21, 12, 21, 12));

        wrapper.setLayoutParams(new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrapper;
    }

    private void showError() {
        BulletinFactory.of(RegexFilterEditActivity.this).createSimpleBulletin(R.raw.error, getString(R.string.RegexFiltersAddError)).show();
    }
}
