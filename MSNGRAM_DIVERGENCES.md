# MSNGRAM_DIVERGENCES

Every intentional difference between this branch and the upstream base is listed here.
Base: `NextAlone/Nagram` tag `1261` (commit `a1985a39`), imported verbatim.

## Identity

| Area | Upstream `1261` | MSNgram |
| --- | --- | --- |
| `APP_PACKAGE` | `org.telegram.messenger` | `com.msngram.messenger` |
| `APP_VERSION_NAME` | `13.2.2` | `13.2.2` (unchanged) |
| `APP_VERSION_CODE` | `7303` | `1273` |
| `AppName` / `AppNameBeta` | `Telegram` / `Telegram Beta` | `MSNgram` / `MSNgram Beta` |
| `versionCode` in `TMessagesProj/build.gradle` | hardcoded `1261` | `APP_VERSION_CODE.toInteger()` so the gradle property is authoritative |
| Release keystore | upstream dev key (`8b1f825a…`) | MSNgram release key (`b8485e55…`), same key as all previous MSNgram APKs so installed builds upgrade in place |
| Signing credentials | `KEYSTORE_PASS` / `ALIAS_NAME` / `ALIAS_PASS` | same, with fallback to the repository secrets `WEBPROXY_KEYSTORE_PASSWORD` / `WEBPROXY_KEY_ALIAS` |

Launcher icons: every `ic_launcher_nagram*` resource keeps its resource name (so the
manifest, the activity aliases and the in-app icon chooser keep working unchanged)
but its artwork is replaced by the MSNgram artwork taken from the previous branch.
Where MSNgram had no 1:1 variant, the MSNgram default icon is used.

## CI

`.github/workflows/compile-check.yml` is added (upstream has `debug.yml`, `pr.yml`,
`release.yml` only) and contains three MSNgram-specific adaptations:

1. it also runs on `rebase/**` branches;
2. `scripts/test-localization-generator.py` is only invoked when it exists, because
   that script is an MSNgram addition that is absent on the verbatim base;
3. the `TMessagesProj_Modules/media` build-file rewrite is skipped on the verbatim
   base, because that rewrite targets the newer media submodule pin and breaks the
   pin that tag `1261` ships.

## Not yet ported

No MSNgram feature port has been applied on this branch yet. Feature ports are added
as separate commits, one feature per commit, each with its own compile verification.

## Blocker

A signed release APK cannot be produced from the VPS (no Android SDK). Signing is
exercised only in CI, which needs the `WEBPROXY_*` secrets described above.
