# Implementation Plan - Fix Android Resource Linking Error

The build is failing because `Theme.Material3.DayNight.NoActionBar` is referenced in `themes.xml` but the Material Components for Android library is not included in the project's dependencies. Additionally, the application theme is not explicitly set in the manifest.

## Proposed Changes

### Build Configuration

#### [MODIFY] [app/build.gradle](file:///C:/Users/Owner/AndroidStudioProjects/ReplayRecorderJava/app/build.gradle)
- Add `com.google.android.material:material` dependency to provide the Material3 themes.
- Optionally sync other dependencies with `libs.versions.toml` if preferred, but for now, I'll just add the missing one.

### Manifest

#### [MODIFY] [AndroidManifest.xml](file:///C:/Users/Owner/AndroidStudioProjects/ReplayRecorderJava/app/src/main/AndroidManifest.xml)
- Set `android:theme="@style/Theme.ReplayRecorderJava"` in the `<application>` tag to ensure the app uses the defined theme.

## Verification Plan

### Automated Tests
- Run `./gradlew :app:processDebugResources` to verify that resource linking no longer fails.
- Run a full build: `./gradlew assembleDebug`.

### Manual Verification
- Deploy the app to a device/emulator to ensure it starts without theme-related crashes.
