# AvatarStream

An Android app that replaces your face on a live camera feed with an animated,
procedurally drawn avatar and serves the result over the local network. Use it
as an OBS Studio / YouTube Live / Shorts source without showing your real face.

All face tracking and rendering happens on the phone. Your camera frames never
leave the device — only the rendered avatar is streamed over HTTP as MJPEG.

## Features

- **Live camera tracking** — CameraX front camera (falls back to the back lens)
  feeds ML Kit face detection: head pitch/yaw/roll, gaze, blinks, mouth
  openness and smile.
- **Animated avatar** — a 2D cartoon avatar drawn in code (no image assets):
  head, hair, eyes with gaze and blinking, eyebrows, and a mouth driven by
  tracking data. It idles with breathing and procedural blinking when no face
  is detected.
- **Local MJPEG server** — start/stop from the app on port `8080`; view a
  preview and stats, copy the OBS URL, and read the LAN address right in the app.
- **OBS-ready background modes** — Green, Magenta and Blue chroma-key screens,
  Transparent, or Studio Dark / Cyberpunk Neon backdrops.
- **Stream formats** — 16:9 (1280×720), 9:16 (720×1280, Shorts/Reels/TikTok)
  and 1:1 (720×720) output.
- **Remote controls** — a browser dashboard on the same network can change
  background, aspect ratio, reactions and recalibrate the neutral pose.
- **Calibration & reactions** — reset the neutral head pose, toggle mirroring,
  and trigger Happy, Surprised, Wink Left, Wink Right or Neutral expressions.
- **In-app guide** — a YouTube Live + OBS setup dialog with a copyable OBS link.

## How it works

```
front camera ─▶ CameraManager (CameraX, 640×480 RGBA)
                     │
                     ▼
                FaceTracker (ML Kit) ─▶ FaceTrackingData (smoothed)
                                             │
                                             ▼
                                   AvatarRenderer (Canvas → Bitmap)
                                             │
                        ┌────────────────────┴────────────────────┐
                        ▼                                         ▼
              AvatarView (GLES2 preview)             AvatarHttpServer (MJPEG)
```

| Piece | File | Responsibility |
| --- | --- | --- |
| Camera | `camera/CameraManager.kt` | CameraX preview + analysis, frame → Bitmap, front/back fallback |
| Tracking | `tracking/FaceTracker.kt` | ML Kit face detection → calibrated pose, blink, mouth, smile |
| Tracking model | `tracking/FaceTrackingData.kt` | Immutable pose snapshot, smoothing, expressions |
| Renderer | `rendering/AvatarRenderer.kt` | Composes background + avatar + animated features into a reusable bitmap |
| Artwork | `rendering/AvatarTextureGenerator.kt` | Draws the procedural avatar base, eyes, brows, mouth and backgrounds |
| Preview | `ui/AvatarView.kt` | `GLSurfaceView` that uploads each rendered frame to a GL texture |
| UI | `ui/MainActivity.kt` | Permissions, wiring, controls, debug readout, stream lifecycle |
| Server | `server/AvatarHttpServer.kt` | HTTP server, MJPEG streaming, JPEG encoding, web dashboard, JSON API |

## HTTP endpoints

The server listens on `http://<phone-ip>:8080` while **Start YouTube Stream
Server** is active.

| Route | Response |
| --- | --- |
| `/` | Interactive dashboard: live preview, copyable URLs, remote controls, OBS/YouTube guide |
| `/obs` | Minimal OBS Browser Source page (transparent background, auto-reconnect) |
| `/stream` | `multipart/x-mixed-replace` MJPEG stream |
| `/snapshot` | Single JPEG frame (404 before the first frame is encoded) |
| `/api/status` | JSON: running, fps, activeViewers, backgroundMode, aspectRatio, emotion, faceDetected, uptimeSeconds |
| `/api/config` | Query-param control: `bg=green\|magenta\|blue\|transparent\|studio\|neon`, `ratio=16:9\|9:16\|1:1`, `emotion=happy\|surprised\|wink_l\|wink_r\|pout\|none`, `calibrate=true` |

Example remote calls:

```
http://192.168.1.42:8080/api/config?bg=green
http://192.168.1.42:8080/api/config?ratio=9:16
http://192.168.1.42:8080/api/config?emotion=happy
http://192.168.1.42:8080/api/config?calibrate=true
```

The server is plain HTTP with no authentication or encryption. Anyone on the
same network who knows the address can view the stream or call the API — use it
on a network you trust and stop the server when finished.

## Using it with OBS / YouTube Live

1. Connect the phone and PC to the same Wi-Fi network.
2. Launch the app, grant camera permission, and wait for tracking to initialise.
3. Tap **Start YouTube Stream Server**. The app shows the dashboard URL and the
   OBS Browser Source URL (`http://<phone-ip>:8080/obs`).
4. In OBS Studio, add a **Browser** source and paste the OBS URL (1280×720 for
   16:9, or set the size to match the selected aspect ratio).
5. Pick a chroma background in the app or dashboard. If using Green/Magenta/
   Blue, add a **Chroma Key** filter to the Browser source in OBS to make the
   background transparent.
6. In OBS: **Settings → Stream → Service: YouTube – RTMPS**, connect your
   account or paste a stream key, then **Start Streaming**.

You can also add `http://<phone-ip>:8080/stream` as an OBS **Media Source** or
VLC network stream.

## Build

Requirements:

- JDK 17 or newer
- Android SDK Platform 36 (`compileSdk = 36`, `targetSdk = 35`, `minSdk = 26`)
- Gradle wrapper 8.11.1 (bundled `gradlew`; bootstraps the wrapper JAR and
  checks its SHA-256 if `gradle-wrapper.jar` is missing)
- Android Gradle Plugin 8.10.1, Kotlin 2.3.20

```sh
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk` and includes
`armeabi-v7a` and `arm64-v8a` ABIs.

Point Gradle at your Android SDK with `ANDROID_HOME` / `ANDROID_SDK_ROOT` or a
`local.properties` file containing `sdk.dir=/path/to/android-sdk`.

Requests at runtime: **Camera** permission. A small picture-in-picture camera
preview is shown in the app; if permission is denied the avatar still runs in
idle mode.

## Known limitations

- The avatar is a built-in procedural 2D cartoon face, not a 3D or custom
  model/skin loader.
- Mouth movement follows ML Kit's mouth-openness signal, so it is approximate
  lip-sync rather than phoneme-accurate speech.
- The stream is video-only MJPEG: there is no audio capture, no in-phone
  recording, and no RTMP publishing. Use OBS (or similar) for streaming and
  recording.
- Rendering pauses when the app is backgrounded, which freezes the stream
  until the app returns to the foreground.
- Plain HTTP with no authentication; intended for trusted local networks.
