# Offline voice engine (experimental)

This branch introduces a fully on-device speech-input path for Bengali, Hindi, and English. Hindi speech is explicitly in scope; Whisper language detection is set to automatic.

## Pipeline

1. Capture 16 kHz mono PCM with Android `AudioRecord` using `VOICE_COMMUNICATION`.
2. Attach Android `AcousticEchoCanceler` and `NoiseSuppressor` to the exact AudioRecord session when the device exposes them.
3. Use local RMS voice activity detection to detect utterance start/end.
4. Save each utterance as a temporary 16 kHz mono PCM WAV file.
5. Transcribe locally with whisper.cpp through the MIT-licensed Whisper Android AAR and multilingual `ggml-base.bin` model.
6. Delete the temporary WAV after transcription.

## First-run download

The multilingual Whisper base model is downloaded from the pinned Hugging Face model revision into app-private storage on first use (about 148 MB); SHA-256 is checked before the model is loaded. No audio is uploaded to a speech-recognition service. Internet is needed only to obtain the model and for the existing chat/TTS backend.

## Important limitations

- Android AEC availability and effectiveness depend on the phone's audio implementation. If AEC is unavailable, barge-in falls back to final-text echo classification and may be slower.
- Whisper file transcription is not token-streaming. Speech is delivered after the utterance ends and local inference completes.
- The model is multilingual and uses automatic language detection; Bengali/Hindi/English accuracy and latency still require testing on the target Realme handset.
- The existing Gemini TTS voice path is intentionally unchanged. Chat and TTS still use the user's existing Gemini key/quota; this branch adds no paid STT API.

This branch is experimental until a successful APK build and on-device loudspeaker tests are completed.
