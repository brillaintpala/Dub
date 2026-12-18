# YouDub AI (Android)

A native Kotlin/Jetpack Compose Android application for authorized local video import, NVIDIA NIM dubbing requests, on-device translation-pack downloads, media downloads, local history, and Media3 playback.

## Build

- Android Studio Ladybug or newer
- JDK 17
- Android SDK Platform 35 and Build Tools installed

Open this directory in Android Studio and sync the Gradle project, then run **Build > Build Bundle(s) / APK(s) > Build APK(s)**. For a debug APK:

```sh
./gradlew assembleDebug
```

For a signed release APK, create a keystore, configure the local `keystore.properties` file described below, and run `./gradlew assembleRelease`.

The APK is normally written to `app/build/outputs/apk/debug/app-debug.apk`. Release signing reads a local, git-ignored `keystore.properties` with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`; create a keystore and fill those values before producing a distributable release APK. Never commit signing keys or API keys.

## Implemented

- Native Material 3 AMOLED Compose interface with Home, Downloads, Offline Models, History, and Settings.
- Local video selection using Android's Storage Access Framework; URI permission is retained.
- YouTube oEmbed metadata preview (title and thumbnail only). Video duration is not exposed by oEmbed and is shown as unavailable.
- No YouTube stream downloading, DRM bypass, authentication circumvention, or restriction bypass. The download screen uses Android DownloadManager for direct HTTPS media URLs, and rejects YouTube hosts.
- NVIDIA key stored with AndroidX Security Crypto/Android Keystore-backed encryption; no key is included in source.
- Explicit model discovery action via NVIDIA's OpenAI-compatible `/v1/models` endpoint, with clear error handling if listing is not enabled for the account.
- WorkManager background foreground-service worker with progress, cancellation, persistence, and bounded exponential retry for network/rate-limit failures.
- Audio-track decoding from local media using Android MediaExtractor/MediaCodec, writing converted mono PCM incrementally to disk instead of loading the video or full audio into RAM.
- Cloud ASR uses NVIDIA Riva gRPC with the NVIDIA-hosted Whisper large-v3 function ID and 30-second PCM chunks; the local decoder streams only mono 16 kHz PCM to a temporary file. Translation uses NVIDIA's OpenAI-compatible chat completions endpoint and Magpie multilingual speech generation uses NVIDIA's documented NVCF invocation endpoint. Model access, endpoint availability, rate limits, and free-tier quotas depend on NVIDIA and the user's account; failures are surfaced rather than treated as success.
- Completed dub output cache keyed to the source URI, source size, target language, and model pipeline version.
- Generated translated speech (WAV), transcript text, and SRT output are stored in the app's Movies/YouDub AI directory. The SRT is currently one full-duration cue because Riva word timestamps are not yet mapped through translated/TTS alignment.
- Cloud target selector covers the 12 language locales listed by NVIDIA Magpie's multilingual voice model, and voice IDs are discovered from NVIDIA's voice catalog and cached locally for seven days. Offline translation exposes the installed ML Kit language set rather than the cloud voice list; target packs download on first use and translation executes locally after installation.
- Media3 ExoPlayer local playback and a tunneling-enabled track selector request; Media3/device track selection falls back when the device or selected tracks cannot tunnel.
- Persistent Room job history and independently persisted user preference toggles.

## Important scope/limitations (not represented as complete features)

This checkout does **not** yet produce a muxed dubbed video. It exports generated speech and an SRT separately; no audio mixing/alignment or final video remux is implemented. ASR is requested as plain text and the SRT is a single full-duration cue, so it is not word- or sentence-synchronized. The player currently plays the source video; generated WAV/SRT are not attached as selectable tracks. There is no in-app caption editor, VTT exporter, voice chooser, real pause/resume control, PiP/background media session, or per-stage cache beyond reusing a completed output. The visible independent settings are persisted preferences, but not every setting changes the current worker behavior.

Offline mode is deliberately described narrowly: **offline translation** is implemented using downloaded ML Kit translation packs. This project does not bundle/download Whisper/Piper/Argos models, and does not claim fully offline transcription or dubbing. Android system speech packs/TTS may be available on some devices, but this app does not manage them or use them to dub a video.

## NVIDIA API setup

Create a key through the NVIDIA API Catalog, paste it in Settings, and save it. Use **Discover models** to query whether `/v1/models` is exposed for the account. The selected catalog models/endpoints are subject to NVIDIA's current API catalog behavior; this app does not auto-provision quota or imply that free-tier access exists. A failed or unsupported endpoint is reported in the job's persisted status. Do not paste keys into issue trackers or logs.

## Privacy and storage

Media selection uses document URIs. Extracted temporary audio is held in the app cache and deleted after a job. Final generated assets are in the app-specific external Movies directory; uninstalling the app removes that app-specific media. The NVIDIA key is encrypted at rest. Source audio and transcript text are sent to NVIDIA only after the user starts a cloud job.
