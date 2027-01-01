# Play Store emulator job

- run: `53082808533` attempt `1`
- commit: `c553d9d5dc25f9a5b0cf787892e11d32923fc349`
- system image: `system-images;android-30;google_apis_playstore;x86_64` (Play Store image)
- KVM: usable by the emulator (`emulator -accel-check`)
- Emulator booted with `-gpu swiftshader_indirect`
- `com.android.vending` (Play Store) is installed: **no**

**FAILED:** this image is supposed to include the Play Store and does not; wrong system image or AVD creation fell back
