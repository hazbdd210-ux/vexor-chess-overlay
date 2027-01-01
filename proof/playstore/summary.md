# Play Store emulator job

- run: `53149443722` attempt `1`
- commit: `ae1b369eb00b85316040654bf09701c5dec9c374`
- system image: `system-images;android-30;google_apis_playstore;x86_64` (Play Store image)
- KVM: usable by the emulator (`emulator -accel-check`)
- Emulator booted with `-gpu swiftshader_indirect`
- `com.android.vending` (Play Store) is installed: **no**

**FAILED:** this image is supposed to include the Play Store and does not; wrong system image or AVD creation fell back
