# StemStudio 0.2 — separation preview
- Standalone local Android build; no Sofia Orchestra source is modified.
- Model: HT-Demucs 6s, MIT, Meta AI authors Alexandre Défossez, Simon Rouard et al. ONNX export by StemSplit, https://huggingface.co/StemSplitio/htdemucs-6s-onnx . Source: https://github.com/facebookresearch/demucs .
- Exact model SHA256 is checked in the build. The model accepts stereo 44.1 kHz chunks and returns 6 source categories. "Other" is a real residual category, not automatic discovery of arbitrary instruments. Silence is filtered by relative RMS, not guessed identity.
- The previous no-model duplicate-mix fallback is removed. Failure is reported explicitly.
- Audio is kept on the phone: model inference, mix, solo, mute, pan, WAV/M4A export with the Android document picker. The playback mixer uses a common sample timeline. Synthetic contract/mixer tests are not evidence of real-song quality or phone performance.
- Open-vocabulary instrument discovery, instrument timbre replacement, MP3 export and real-device validation are further work. Do not market the preview as arbitrary instrument separation.

The debug preview uses its own application ID (com.sofia.stemstudio.preview), so it can be installed alongside the original without uninstalling it.

### 0.2.2 Preview: first phone feedback
OPPO device: MP3 5–7 MB and WAV 10 MB exited the app; only a very short WAV loaded. Cause not conclusively known. This revision disables native CPU arena/memory-pattern retention, reuses pinned input and output buffers, adds a durable last-stage diagnostic, displays original and decoded audio duration, and adds a one-tap per-track audition. Requires another physical device test; no performance or stability guarantee until then.

### Separate Lite variant
Uses the pinned MIT-licensed jPaauwe/demucs-android native engine with the same six-source Demucs weights. One CPU segment, two compute threads, GPU disabled for the initial test. The arm64 APK installs side by side as com.sofia.stemstudio.lite. Other remains the unresolved mixture; neither comparison app can automatically discover arbitrary instruments. The mobile device must verify actual speed, RAM use and sound quality.
