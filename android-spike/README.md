# ReTraktor Android spike

Build the arm64 debug APK from this directory. Set `ANDROID_HOME` to the Android SDK with API 34 installed. Use JDK 21, NDK 30.0.16248370, the Rust `aarch64-linux-android` target, and cargo-ndk.

```sh
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
(cd rust && cargo ndk -t arm64-v8a -P 26 -o ../app/src/main/jniLibs build --release --locked)
./gradlew assembleDebug testDebugUnitTest
```

The APK is at `app/build/outputs/apk/debug/app-debug.apk`. Run `cargo test --locked --manifest-path rust/Cargo.toml` for the Rust timing and waveform tests.

Connect the MX2 and run **Rust latency MX2**. The first tone plays through channels 1–2 for two seconds, and the second plays through channels 3–4 for two seconds. Disconnect external audio for **Rust latency speaker** to use the phone speaker as Android's default route. Reconnect the MX2, start **Press-to-click**, and tap pads. Press it again to stop and tap **Copy Log**.

CPAL's AAudio backend uses fixed sizes to request callback frames. The log shows the reported callback size and the observed frame range. Output latency is CPAL's playback timestamp minus its callback timestamp. CPAL substitutes a current-time estimate when AAudio cannot supply a timestamp, so the spike drops offsets below 0.1 ms. Press-to-click measures from entry to Android's MIDI receiver to the audio callback that writes the click. Rapid MIDI events in the same callback window share a single click. CPAL's default features leave its optional AAudio low-latency performance mode disabled.
