# ByteDump (Native Android)

Minimal, zero-modification USB serial raw byte dumper built for high-speed capture without dropping packets.

## Architecture
- **Pre-allocated 16 MiB circular buffer (`ByteRingBuffer.kt`)**: Single flat `ByteArray` with monotonic atomic indices. Zero heap allocations on the hot path.
- **High-priority USB reader thread**: Runs at `Process.THREAD_PRIORITY_URGENT_AUDIO` with a single reused 64 KiB scratch buffer. Never touches disk or UI.
- **Dedicated `FileOutputStream` writer thread**: Drains contiguous spans straight from the circular buffer backing array (zero copy, at most 2 syscalls per wraparound) directly to disk.
- **Public storage default**: Auto-saves to `Downloads/ByteDump/serial_dump_YYYYMMDD_HHmmss.bin` via `MediaStore.Downloads` (Android 10+, with legacy Downloads fallback on Android 8–9), accessible in any file manager app.
- **Periodic UI reporting**: Updates the displayed file size and foreground notification every 500 ms using `AtomicLong` counters.
- **Screen-off resilience**: Uses a `connectedDevice` foreground service and a `PARTIAL_WAKE_LOCK`.

## Build & Install
1. Unzip `ByteDump-Android.zip` and open the folder in Android Studio.
2. Let Gradle sync (downloads `usb-serial-for-android:3.8.1` from JitPack).
3. Connect your Android phone with USB debugging enabled and click **Run** (or run `./gradlew assembleDebug`).
4. Plug your USB serial adapter into the phone via USB-C OTG, pick the baud rate, and tap **Start Capture**.
