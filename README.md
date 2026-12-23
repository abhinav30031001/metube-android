# MeTube (`com.metube.player`) v1.0

A lightweight, privacy-hardened standalone YouTube Video client for Android built with **Kotlin 2.0.0**, **Jetpack Compose (Material 3)**, and **AndroidX Media3 1.3.1**.

## Security & Privacy Architecture
- **Keystore AES-256-GCM AEAD Storage (`LocalCrypto`, `SafeAtomicFile`):** Watch History, Watch Later, Subscriptions, and Downloads index are encrypted at rest with AAD binding.
- **SSRF & DNS Rebinding Defense (`UrlPolicy`, `SafeDns`):** Strict HTTPS allowlists; blocks loopback, private LAN, CGNAT, and link-local IPs.
- **Zero Broad Storage Permissions:** Offline exports use Android's Storage Access Framework (`CreateDocument`) with a 6-layer pipeline (authority allowlist, sandbox containment, 64-byte magic-byte check, `"wt"` + POSIX `fsync()`, byte-count verification, and `deleteDocument` rollback).
- **SHA-256 Backup & Restore v2:** Integrity-checked JSON export/import with Unicode RTLO stripping and SSRF URL sanitization.
- **IPC & Diagnostics (`PackageValidator`, `DiagnosticSanitizer`):** MediaSession caller verification, `allowBackup="false"`, `usesCleartextTraffic="false"`, and log scrubbing.

## Video & Audio Engine
- **Multi-Tier Video Extraction (`VideoStreamResolver`):** Tier 1 `VISIONOS` Progressive (`MergingMediaSource` up to `4K 60fps` + non-DRC studio audio), Tier 2 `VISIONOS_HLS` Adaptive `.m3u8`, Tier 3 `IOS` HLS backup (ANDROID_VR was removed: YouTube returns HTTP 403 for all its formats since 2026-08-17).
- **Bit-Transparent Audio:** Native `MediaCodec` pipeline (`EXTENSION_RENDERER_MODE_ON`), zero `LoudnessEnhancer` compression, and linear `-14 LUFS` attenuation only when `loudnessDb > 0`.
- **Network Resilience:** Never auto-skips on weak/dropped internet; displays a Retry overlay and auto-resumes when connectivity returns.
- **UX:** Fullscreen landscape mode, double-tap ±10s seek, Picture-in-Picture (PiP), Background Play toggle, closed captions (`.vtt`), and playback speed (`0.5x`–`2.0x`).
