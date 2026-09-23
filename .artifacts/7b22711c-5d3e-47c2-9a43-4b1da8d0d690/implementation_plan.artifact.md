# Implementation Plan - Fix Android Resource Linking Error

The project fails to build because it references `Theme.Material3.DayNight.NoActionBar` in its theme configuration (`themes.xml`), but the Material Design components library is not included in the project's dependencies. Additionally, the application theme is not applied in the `AndroidManifest.xml`.

## Proposed Changes

### Build Configuration

#### [MODIFY] [app/build.gradle](file:///C:/Users/Owner/AndroidStudioProjects/ReplayRecorderJava/app/build.gradle)
- Add `com.google.android.material:material` dependency to provide the missing Material3 theme.
- Add `androidx.appcompat:appcompat` dependency as it is commonly required when using Material themes and provides backward compatibility.

### Manifest Configuration

#### [MODIFY] [AndroidManifest.xml](file:///C:/Users/Owner/AndroidStudioProjects/ReplayRecorderJava/app/src/main/AndroidManifest.xml)
- Set `android:theme="@style/Theme.ReplayRecorderJava"` in the `<application>` tag to ensure the defined theme is used by the app.

## Verification Plan

### Automated Tests
- Run `./gradlew :app:processDebugResources` to verify that resource linking now succeeds.
- Run a full build using `./gradlew assembleDebug`.

### Manual Verification
- Deploy the app to a device/emulator to ensure the theme is correctly applied and the UI renders as expected.
