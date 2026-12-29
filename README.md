# GTNH Chronicle Director

Local ReplayMod camera, render queue, preview and editing companion for GT New Horizons 2.9.3. Opt in to game SFX for a stereo AAC MP4 and a sample-aligned lossless WAV. No desktop or microphone recording is involved. [Audio guide and audible canary](docs/AUDIO.md). It drives the real game renderer and requires the supported ReplayMod fork and local FFmpeg; it is not a headless Minecraft renderer.

- Current source baseline: **1.1.0**
- [中文使用说明](README.zh-CN.md) · [Build instructions](BUILD.md) · [Camera](docs/CAMERA.md) · [Batch workflow](docs/BATCH.md) · [Validation](docs/CLOUD-VALIDATION.md)
- Companion event recorder: [GTNH Chronicle](https://github.com/Asriel1134/gtnh-chronicle).

The local GPU render canary still needs to be validated on a real GTNH client. Do not commit recordings, rendered video, private job queues or session data. Third-party notices are retained under `licenses/`.

## Releases

[Download official releases](https://github.com/Asriel1134/gtnh-chronicle-director/releases). Main branch commits and pull requests build, test and validate the distribution without publishing a Release. Push a matching stable version tag (`vMAJOR.MINOR.PATCH`) to publish the verified assets and automatic release notes; the workflow rejects malformed or mismatched tags. See [release procedure](CONTRIBUTING.md#releasing).
