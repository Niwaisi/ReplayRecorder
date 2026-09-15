# Fix Android Resource Linking Failed Error

The project fails to build because it references `Theme.Material3.DayNight.NoActionBar` in its theme files, but the Material Components for Android library is not included in the project's dependencies. Additionally, the application theme is not explicitly set in the `AndroidManifest.xml`.

## User Review Required

> [!IMPORTANT]
> I will be adding `com.google.android.material:material` and `androidx.appcompat:appcompat` to the project dependencies. These are standard libraries for modern Android development and are required for the Material3 themes used in the project.

## Proposed Changes

### [app] Sub-project

#### [MODIFY] [build.gradle](file:///C:/Users/Owner/AndroidStudioProjects/ReplayRecorderJava/app/build.gradle)
- Add `libs.material`, `libs.appcompat`, and `libs.constraintlayout` to the `dependencies` block. These are already defined in `libs.versions.toml`.

#### [MODIFY] [AndroidManifest.xml](file:///C:/Users/Owner/AndroidStudioProjects/ReplayRecorderJava/app/src/main/AndroidManifest.xml)
- Add `android:theme="@style/Theme.ReplayRecorderJava"` to the `<application>` tag to ensure the application uses the defined theme.

## Verification Plan

### Automated Tests
- Run `./gradlew :app:assembleDebug` to verify that the project builds successfully and resource linking no longer fails.

### Manual Verification
- Deploy the app to a device/emulator to ensure it launches correctly with the intended theme.
