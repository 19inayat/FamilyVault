# Security audit (December 2026, v0.3.4 -> v0.4.0)

| # | Severity | Finding (before) | Fix |
|---|---|---|---|
| 1 | Critical | CI generated a signing keystore and **committed it with its password** to this public repo. Anyone could sign an "update" that installs over the real app and reads its data. | Keystore removed; signing only from Actions secrets; new key with v3 proof-of-rotation so the leaked key is no longer trusted on Android 9+. The old key remains in git history, so treat it as public. |
| 2 | High | Shipped APK was a **debug** build (`debuggable=true`), allowing `adb run-as` access to app data. | Release build: minified, not debuggable. |
| 3 | High | If no fingerprint/screen lock was configured, the vault **opened with no authentication**. | App PIN required in that case (PBKDF2, 120k iterations, escalating lockout). |
| 4 | High | Any database-open or key error **silently deleted the database** and created an empty one. | Errors are shown; data is never deleted without typed confirmation. |
| 5 | High | SQL injection in document search (user text concatenated into SQL). | Bound parameters for FTS and LIKE queries. |
| 6 | Medium | No auto-lock: vault stayed open in the background indefinitely. | Locks when the app leaves the screen and after 1-15 min idle. |
| 7 | Medium | Pages scanned via "Move to existing"/"Create new" were never linked to the record; abandoned scans left orphaned encrypted files. | All save paths attach pages; discarded scans are deleted. |
| 8 | Medium | Versioning stored a fake path for archived pages. | Old pages are relabelled `ARCHIVED_Vn` and listed in history. |
| 9 | Medium | Every source file existed twice (one copy prefixed with an invisible U+200B character) and CI picked one copy at random and overwrote `build.gradle.kts`, so builds didn't match the repo. | Single source tree; CI builds the repo as-is with the Gradle wrapper. |
| 10 | Medium | CI had `contents: write` and pushed commits. | `contents: read`. |
| 11 | Low | No activity log, backup or restore. | Hash-chained activity log; encrypted portable backups. |
| 12 | Low | Startup cleanup query could be extended to delete real members (one copy deleted every "Unknown Member"). | Only the old test profile is removed. |

## Known limitations
- The Keystore key is not bound to user authentication, so the biometric/PIN gate is enforced by the
  app, not the hardware. Binding it would make the vault unrecoverable whenever fingerprints change.
- Android 8.x devices do not support key rotation and still verify the legacy signature.
- The vault is single-user and device-local; there are no server-side roles.
