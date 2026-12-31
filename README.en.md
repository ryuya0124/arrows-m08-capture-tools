# arrows Capture Tools

[日本語](README.md)

A Vector module for the stock screen recorder on the Japanese FCNT arrows Alpha (M08, Android 16 / API 36, arm64-v8a). The package name is `net.ryuya_dev.arrowscapture`.

## Features

| Setting | Default | Behavior |
| --- | --- | --- |
| Enable capture tools | On | Turning this off preserves your individual settings. |
| Correct black bars on rotation | On | Rotate the picture to fit the original recording resolution. |
| Ignore half turns | Off | With rotation correction enabled, keep the first orientation for each axis. |
| Lock to one window | Off | Keep the main window of the first activity in an app recording. |
| Record audio from the selected app only | On | Choose the default playback audio scope for app recordings. |

In the stock app recording dialog, select internal audio or microphone plus internal audio. Choose **Selected app only** or **Entire device** under **Playback audio** for this recording. The control is disabled for microphone-only and silent recordings and hidden for full-screen recordings.

## Setup

1. On an M08 running Vector with libxposed API 102, run `scripts/safe-install.sh -s <serial> <signed-apk>`. The check requires root access on the device.
2. Enable arrows Capture Tools for the system framework (`system`) and `com.android.systemui`. Reboot after first activation.
3. Open the app and tap **Refresh status**. Check both host PIDs and their crash protection status. The expected result for system_server is **Reflection**. Once SystemUI finishes initializing, start the stock recorder from Quick Settings.

Stop recording and close the recording dialog before upgrading. Use the same script for updates. Automatic reload is disabled. **Refresh status** only runs diagnostics. Use **Check and reload pending or failed processes** to apply updates or retry initialization.

**If Vector dex2oat is contaminated, do not update APKs, compile, or reload. Fully reboot the device.** A soft restart or crash protection reset cannot clear contamination. Installation always requires a successful check. If the app lacks root access for a direct FD check, manual reload and crash protection reset remain available on a normal boot with no recorded contamination. After a soft restart, both actions require a successful check. Other installation methods bypass this check.

After three consecutive startup failures, hooks are disabled for that host on the next launch. Once the cause is resolved, use **Reset crash protection**.

## Design

The module adapts rotation correction, window locking, and playback selection from GalaxyCaptureTools. The M08 recorder lives in SystemUI, so the port omits Samsung-specific recording apps and custom pickers.

- In system_server, only SystemUI-owned recording mirrors are adjusted. The stock SurfaceControl transaction transforms all mirrors, including overlays. Window locking uses a single main window and hides it while the frame is empty during layout. No frame copies to the CPU or video re-encoding are required.
- In SystemUI, the launch token and task ID identify a one-use audio choice for up to 60 seconds. For app-only playback, a permission-protected request verifies the active projection owner and resolves the target UID. The UID filter is applied while building playback capture.
- SystemUI reads the `arrows_capture_tools` RemotePreferences group and sends settings to system_server via a permission-protected broadcast. Recording hooks register after the first settings update. Each host keeps its own crash guard in device-protected storage.
- system_server uses reflection alone to resolve hooks and deoptimize methods and constructors in `ContentRecorder`. Only SystemUI uses DexKit. It caches hook targets and their callers separately and falls back to known signatures if target resolution fails.

## Limitations

- Previous checks covered installation and settings UI launch of an R8-optimized signed release on an M08, plus resolution and cache restoration of all 12 legacy DexKit bindings using the M08's `services.jar` and `SystemUI.apk`. Recording, live preference changes, and hot reload with the updated hooks have not been tested on a device. Private interfaces may change with firmware updates.
- Different aspect ratios can leave margins to preserve the full image. If the locked activity exits, the recording can remain blank. Disabling the lock or the master switch during a locked recording stops it to avoid widening the capture area.
- Audio scope is fixed at recording start. App-only recording fails to start if the UID cannot be verified. Apps sharing a UID cannot be separated.
- System restrictions on protected screenshots and recordings, call and VoIP audio, and apps that opt out of playback capture remain in effect.

## Build

Use JDK 21, Android SDK Platform 37.2, Android SDK Build Tools, and the included Gradle 9.9.4 wrapper. Set `ANDROID_HOME` to your SDK directory.

```sh
./gradlew testReleaseUnitTest assembleDebug assembleRelease
```

Outputs are in `app/build/outputs/apk/{debug,release}/`. Release uses R8 and resource shrinking. Set `ARROWS_CAPTURE_SIGNING_PROPS` to an external signing file or use `~/.android/keystores/arrows-m08-capture-tools-signing.properties`. Without a file, the release is unsigned. The keys are `storeFile` (absolute path), `storePassword`, `keyAlias`, and `keyPassword`. PKCS12 stores generated by keytool use the store password for the key. Keep signing files and keys outside the repository.

## License

[MIT](LICENSE). Includes code adapted from arrows-m08-fjhome-tweaks and GalaxyCaptureTools.

## Support development

If this project helps you, consider supporting my work on [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Support development](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
