# Play Store emulator job

- run: `53092163566` attempt `1`
- commit: `0a3f8b7ed5709c5f221a3f09b9287c5a37450168`
- system image: `system-images;android-30;google_apis_playstore;x86_64` (Play Store image)
- KVM: usable by the emulator (`emulator -accel-check`)
- Emulator booted with `-gpu swiftshader_indirect`
- `com.android.vending` (Play Store) is installed: **no**

**FAILED:** this image is supposed to include the Play Store and does not; wrong system image or AVD creation fell back
