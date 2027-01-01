# Play Store emulator job

- run: `53077137896` attempt `1`
- commit: `3f9147ede007dadc48455e5c509e8a75e35756a7`
- system image: `system-images;android-30;google_apis_playstore;x86_64` (Play Store image)
- KVM: usable by the emulator (`emulator -accel-check`)
- Emulator booted with `-gpu swiftshader_indirect`
- `com.android.vending` (Play Store) is installed: **yes**
- Play Store version: `versionCode=82043300 minSdk=16 targetSdk=29`
- screenshot: `screenshots/03-playstore.png`
- screenshot: `screenshots/04-app-on-playstore-image.png` (the app on the Play Store image)

## Optional path, not part of the proof: Google account sign-in and a Play Store install

Not attempted. Missing: `PLAY_ACCOUNT_EMAIL,PLAY_ACCOUNT_PASSWORD,PLAY_APP_PACKAGE`.

This is no longer required for the app proof. The emulator-proof job installs the real chess.com app from a public mirror and proves the overlay on top of it, so nothing here blocks that.

What this needs:
1. A Google account that can sign in to the Play Store, added as repo secrets `PLAY_ACCOUNT_EMAIL` and `PLAY_ACCOUNT_PASSWORD` (a dedicated test account, never his main one).
2. The Play Store package id of the app to install, added as `PLAY_APP_PACKAGE` (for example `com.chess`).

Two-factor prompts, a device-approval tap, or Play's own first-run dialogs can still stop an unattended sign-in, so that path is written but has never been run here. It stays off until the secrets exist.
