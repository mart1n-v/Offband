# Offline Connect

Offline, delay-tolerant messaging between whoever happens to be nearby, with no internet, no
server and no sign-up. See [idea.md](idea.md) for the vision and
[mesh_limitations.md](mesh_limitations.md) for the engineering constraints. The first demo spec
is in [demo-implementation.md](demo-implementation.md). The app has since moved from that spec's
predefined group to an open network.

## Repository layout

| Path | What it is |
| --- | --- |
| [`apps/android`](apps/android) | The Android app: BLE Coded PHY (long range) transport, foreground relay service, signed and encrypted store-and-forward messaging |

## Quick start

Requirements: JDK 17+ (21 tested), Android SDK with platform 37, and Android 8.0+ phones with
Google Play services.

```sh
cd apps/android
./gradlew assembleDebug testDebugUnitTest          # Windows: gradlew.bat ...
```

Send `apps/android/app/build/outputs/apk/debug/app-debug.apk` to the phones any way you like and
install it. Each person enters a name and taps **Start networking**. That's all the setup there
is. Details are in [apps/android/README.md](apps/android/README.md).
