# Play Store emulator job

- run: `53155892102` attempt `1`
- commit: `591852bff50588a108ffb07086890c23b544b2a1`
- system image: `system-images;android-30;google_apis_playstore;x86_64` (Play Store image)
- KVM: usable by the emulator (`emulator -accel-check`)
- Emulator booted with `-gpu swiftshader_indirect`
- `com.android.vending` (Play Store) is installed: **no**

**FAILED:** this image is supposed to include the Play Store and does not; wrong system image or AVD creation fell back
