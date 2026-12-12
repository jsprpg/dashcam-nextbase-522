# Nextbase 522 Dashcam Android App

- Build a native Android application in Kotlin using Gradle, Jetpack Compose, and Material 3.
- Target Android 10 or newer and preserve offline-first behavior.
- Integrate Nextbase 522 Wi-Fi camera access through configurable HTTP/RTSP endpoints; do not assume proprietary endpoints without confirming protocol support.
- Never store MEGA passwords or OAuth tokens in plain source files or logs.
- Use AndroidX WorkManager for uploads and Room for persisted metadata.
- Use AndroidX Security Crypto or Android Keystore-backed storage for secrets.
- Respect both the app-defined upload limit and the real MEGA account quota.
- Add clear placeholders for camera host and MEGA OAuth application configuration.
- Use Media3 ExoPlayer for video playback and support local files plus streamed files.
- Build a basic trajectory timeline with GPS metadata when GPS data is available.
- Keep UI, data, and network layers separated.
- Update README.md with build, signing, camera pairing, and MEGA configuration steps.
