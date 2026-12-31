# ai-audiobook-tts
AI 听书 · 多人朗读 TTS 引擎（Kokoro 本地多音色 + LLM 角色识别）- Android APK 发布仓库

## 构建说明

- `app/libs/sherpa-onnx-2.0.4.aar` 与 `app/src/full/assets/tts/`（内置模型）不进 git
- AAR 从 [sherpa-onnx Releases](https://github.com/k2-fsa/sherpa-onnx/releases) 下载 v2.0.4 放入 `app/libs/`
- 模型获取：精简版 APK 首次在设置中心下载；或直接安装 Release 里的完整版 APK
