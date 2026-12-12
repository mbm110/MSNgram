package tw.nekomimi.nekogram;

public class DialogConfig {
    public static final String customForumTabPrefix = "customForumTabs_";

    public static final int FORUM_LAYOUT_DEFAULT = 0;
    public static final int FORUM_LAYOUT_TABS = 1;
    public static final int FORUM_LAYOUT_LIST = 2;
    public static final int FORUM_LAYOUT_SIDEBAR = 3;

    public static String getCustomForumTabsKey(long dialogId) {
        return customForumTabPrefix + dialogId;
    }

    public static String getCustomForumTabsModeKey(long dialogId) {
        return customForumTabPrefix + dialogId + "_mode";
    }

    public static int getCustomForumTabsMode(long dialogId) {
        return NekoConfig.getPreferences().getInt(getCustomForumTabsModeKey(dialogId), FORUM_LAYOUT_DEFAULT);
    }

    public static void setCustomForumTabsMode(long dialogId, int mode) {
        NekoConfig.getPreferences().edit().putInt(getCustomForumTabsModeKey(dialogId), mode).apply();
        if (mode != FORUM_LAYOUT_DEFAULT) {
            setCustomForumTabsEnable(dialogId, true);
        }
    }

    public static boolean isCustomForumTabsEnable(long dialogId) {
        return NekoConfig.getPreferences().getBoolean(getCustomForumTabsKey(dialogId), false);
    }

    public static boolean hasCustomForumTabsConfig(long dialogId) {
        return NekoConfig.getPreferences().contains(getCustomForumTabsKey(dialogId))
            || NekoConfig.getPreferences().contains(getCustomForumTabsModeKey(dialogId));
    }

    public static void setCustomForumTabsEnable(long dialogId, boolean enable) {
        NekoConfig.getPreferences().edit().putBoolean(getCustomForumTabsKey(dialogId), enable).apply();
    }

    public static void removeCustomForumTabsConfig(long dialogId) {
        NekoConfig.getPreferences().edit().remove(getCustomForumTabsKey(dialogId)).apply();
    }
}
