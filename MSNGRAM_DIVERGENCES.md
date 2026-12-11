# MSNgram — divergences from the Nagram base

Pinned base: **Nagram 13.2.2**, tag `1261` = `a1985a39e3165ed82fe842c65d09ff08e19e06cf`
(upstream `NextAlone/Nagram`). Branch `rebase/nagram-13.2.2` is created by pushing that exact
commit, so `HEAD == a1985a39e3` until our first change. Every conflict in a future sync comes
from the list below and nowhere else.

Rules for this file:

- one entry per intentional difference, with **what / where / why / how to keep it in the next sync**;
- an entry is written in the same commit that introduces the change, never later;
- if a difference cannot be kept cleanly, it is reported to Mohsen instead of being dropped.

## 1. Identity

| # | What | Where | Why | Keep in next sync |
|---|------|-------|-----|-------------------|
| I1 | `applicationId = "com.msngram.messenger"` | `TMessagesProj/build.gradle` (`defaultConfig`) | installed app identity, stable signing lineage, updater continuity | re-apply the one-line override; never let the base's `xyz.nextalone.nagram` win |
| I2 | `APP_PACKAGE=com.msngram.messenger` | `gradle.properties` | keeps build metadata truthful next to the hardcoded id | re-apply |
| I3 | app label `@string/AppName` (+ `AppName` = `MSNgram`) instead of `@string/NekoX` | `AndroidManifest.xml`, `res/values/strings.xml` | launcher/settings show MSNgram, not Nagram | re-apply label ref + value |
| I4 | launcher icons remapped `ic_launcher_nagram*` → `ic_launcher_msngram*` (56 references) | `AndroidManifest.xml` `<activity-alias>` entries | our artwork is the shipped identity | re-map new aliases the base adds; see §2 for the ones without MSN art |
| I5 | brand strings in `strings_nekox.xml` values | `res/values/strings_nekox.xml` | user-visible name | re-apply the same value substitutions; key names stay because code references them |
| I6 | our icon resources (`ic_launcher_msngram*`, `msngram_notification*`, `*_solar.xml` icon set) | `TMessagesProj/src/main/res/mipmap-*/`, `drawable*/` | assets the base does not have | additive files, no conflict expected; do not delete on sync |

| I7 | `TMessagesProj/google-services.json` from our fork (client `com.msngram.messenger`, same Firebase project `nagram-x` the base uses) | `TMessagesProj/google-services.json` | the base file only registers `xyz.nextalone.nagram`; the google-services plugin fails configuration without a matching client | keep ours; re-check after a base bump that adds a new Firebase feature |

| I8 | Room database for saved messages: `androidx.room:room-runtime:2.8.4`, `room-compiler:2.8.4`, `room.schemaLocation` | `TMessagesProj/build.gradle` | the Ayu/Gram database is Room-based (schemas 21-26); the base has no Room at all | keep the three lines; if the base ever adds Room of a different version, align on the base version and re-run the DAO compile |
| I9 | ported MsnGram code imports the base `xyz.nextalone.nagram.NaConfig`; our 10 saving keys live in a marked `MSNgram` block inside it | `NaConfig.kt`, `com/radolyn/ayugram/**` | one settings source instead of two config objects, and the preference keys are byte-identical to the shipped fork so user settings survive | re-append the marked block after a base bump; never reintroduce `com.msngram.NaConfig` as a second object |
| I10 | additive sources: `com/radolyn/ayugram/**` (24 core files), `com/radolyn/ayugram/database/**`, `TMessagesProj/schemas/**`, `tw/nekomimi/nekogram/utils/AndroidUtil.java` | those paths | the saving feature and its Room schema | new files only; a sync conflict here means upstream added the same path, so diff content first |

| I11 | Java/Kotlin language level 17 instead of the base's 11 | `TMessagesProj/build.gradle` `compileOptions` + `kotlinOptions` | the ported sources use records and `instanceof` pattern matching (27 sites); converting them to Java 11 would change semantics silently on every future port | two-line change; CI compiles the whole module at 17, and AGP 8.13 + JDK 17 (the base's own CI JDK) support it. If a base bump ever needs 11 back, convert the ported sources instead |

| I12 | Sentry removed: gradle plugin and classpath, the app's `sentry { }` block, the manifest meta-data, the SDK calls in `AnalyticsHelper` (its DSN uploads crashes to the upstream Nagram project) and the now-empty `SentryAnalytics` toggle | `build.gradle`, `TMessagesProj/build.gradle`, `AndroidManifest.xml`, `AnalyticsHelper.java`, `NekoGeneralSettingsActivity`, `NaConfig.kt` | no user data may leave the device to a third party's project | re-remove on every base bump; the app still logs crashes locally through `FileLog` |

## 2. Known gaps in identity (tracked, not yet closable)

- `ic_launcher_nagram_outline`, `ic_launcher_nagram_blockgoogle` and the 9 `ic_launcher_nagram_glass_*`
  aliases are **13.2.2 features**. MSNgram has no artwork for them, and deleting the aliases would
  remove upstream capability. They currently point at the closest MSNgram icon
  (default / google / colorful / blue / blur-blue / niello / dark-blue). Needs Mohsen's decision:
  new MSNgram art, or keep the stand-ins.

## 3. Toolchain (base is older than our previous branch)

| # | Ours before rebase | Nagram 13.2.2 base | Consequence |
|---|--------------------|--------------------|-------------|
| T1 | AGP 9.3.1, Gradle 9.7.1, JDK 21 | AGP 8.13.2, Gradle 8.13, JDK 17 | CI compile-check uses JDK 17 + SDK 36 + NDK 27.2.12479018, per the base's own `debug.yml` |
| T2 | no Sentry / no ObjectBox plugin | Sentry 6.26.0 + ObjectBox 5.4.2 plugins | base builds them; our feature work must not assume they are absent |
| T3 | `jni/boringssl` layout | base tree with its own native gitlinks | native build follows the base; a first compile check gates it |

## 4. Feature port ledger

Filled in as each MsnGram capability is brought over. Status values: `pending` / `ported` /
`replaced` / `blocked`.
