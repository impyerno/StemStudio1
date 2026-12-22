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

## Mega 53 modular preview 0.3.0

User's updated direction: a single offline app with 53 available instrument modules, automatic discovery assisted by a local 4 MB YAMNet classifier and optional manual additional instrument choices. Only one encoder and a single selected instrument head are live per chunk. Outputs go to sample-aligned WAV files and a residual track. Adaptive 1/1.5/2-second analysis windows based on available RAM; separate Android worker process with fallback to 1-second chunks after a worker crash. Neither the classifier nor overlapping taxonomy can guarantee every physical instrument is isolated; broad/child categories are suppressed automatically when possible. All 53 heads are provided, but some (e.g. oboe) may require manual choice because the classifier lacks a specific label.

Official checkpoint: ZFTurbo / MVSep Mega 53 v1.0.21; MIT license on model weights confirmed by its author https://github.com/ZFTurbo/Music-Source-Separation-Training/issues/245. Source code from pinned dfb586a162cf498a7e2b16ae9bf14c58d8b5ec3e. YAMNet from Google, local inference. No user audio leaves the device. Initial desktop experiment: accordion vs reference on public AudioSep demo, 10 seconds, unquantized 2-second overlap windows improved SDR from -0.05 to 6.79 dB, peak RSS ~798 MiB. Fresh ONNX int8 2-second segment peaked ~1534 MiB desktop; 1-second case ~886 MiB. 53 quantized heads and one shared encoder were exported and all 53 validated on synthetic features. This is not a physical Android benchmark; real OPPO installation and full music tests remain necessary.
