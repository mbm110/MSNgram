drop the namespace localisation path this tree cannot feed

LocaleController came from upstream and called
NamespaceLocalizationUtils.getLocalizationAsset{Na,Neko,Nekox}. That class is
generated at build time by a task our buildSrc does not have, and the tree ships
no localization_*_na|neko|nekox.bin assets at all, so the branch could only ever
look up files that do not exist. The method and its two call sites are gone; the
ordinary LocalizationUtils path the fork uses stays.

Three things that would have failed the next stage are fixed while here:
activeAccounts is initialised instead of left null, because LocaleController
iterates it during locale setup and a null set is a crash, not an empty loop; the
helper that called widgetBlock()/mayGiveSwipe() is removed, since this bubble has
no widget engine; and the swipe guard in ChatActivity is back to the fork's form.

Verified before pushing: every Java source parses, each symbol added in the last
two commits has exactly one declaration, NekoConfig gains no duplicate key and
ActionBar no duplicate field.
