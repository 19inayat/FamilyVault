# FamilyVault

Offline Android vault for a family's identity documents and certificates. Scan a card, and the app
reads it (ML Kit OCR + an Indian/Karnataka ID parser), files it under the right family member and
stores it encrypted on the phone.

## Features
- **Scan & parse** 40+ national and Karnataka IDs/certificates; manual entry also works.
- **Folder import** (Add tab > "Import existing documents folder"): pick a folder with one sub-folder
  per member (e.g. `Family/Siraj`, `Family/Ayesha`). Photos and PDFs are read in the background
  (WorkManager, survives closing the app) with EXIF-aware decoding, auto-rotation, two OCR passes and
  per-field validation. Every result gets a confidence score; hard-to-read ones are marked "Check"
  with a preview. Nothing is saved until you review it, and re-scans skip files already imported
  (SHA-256 of the original file). Front/back scans of the same card become pages of one document.
- **Near-duplicate names**: folders or members spelled differently (Siraj / Seeraj / Seraj / Siraaj,
  Mohd / Mohammed, Ayesha / Aisha) are detected with phonetic + edit-distance matching. The app asks
  before moving anything, remembers the spelling you merged, and the Members tab offers to merge
  existing look-alike members.
- **Members**: add, rename (old spelling kept as an alias), set relationship/blood group, delete.
- **Documents**: view details and decrypted scanned pages, edit, delete, automatic versioning when a
  document number changes (old pages kept as "older versions").
- **Search** across names, numbers, types, authorities and scanned text.
- **Expiry tracking**: "expiring soon" list plus optional notifications (30/7/1/0 days) that never
  show names or numbers.
- **Security**: SQLCipher database, keys in Android Keystore, unlock with biometrics/screen lock or an
  app PIN (lockout after repeated failures), auto-lock on leaving the app or after inactivity,
  screenshots blocked, excluded from cloud/device-transfer backup.
- **Activity log**: every unlock, change, view, backup and restore; hash-chained so tampering is detectable.
- **Encrypted backup/restore**: one password-protected file (PBKDF2 + AES-256-GCM) that can move to a new phone.

## Building
CI (`.github/workflows/android-build.yml`) runs unit tests, builds a minified release APK and signs it.
Download the APK from the workflow run's **Artifacts** section.

Local build: `./gradlew assembleRelease` (produces an unsigned APK) or `./gradlew assembleDebug`.

### Signing
Keys are **never** stored in the repository. CI reads these Actions secrets:

| Secret | Meaning |
|---|---|
| `RELEASE_KEYSTORE_B64` | base64 of the current release keystore (PKCS12) |
| `RELEASE_KEYSTORE_PASSWORD` | its password |
| `RELEASE_KEY_ALIAS` | key alias |
| `LEGACY_KEYSTORE_B64` / `LEGACY_KEYSTORE_PASSWORD` / `LEGACY_KEY_ALIAS` | the original key (leaked in git history), used only to sign the rotation proof |

The APK is signed with APK Signature Scheme v3 key rotation: devices with the old build installed
accept the update, and on Android 9+ they then trust only the new key.

See [docs/AUDIT.md](docs/AUDIT.md) for the security audit.
