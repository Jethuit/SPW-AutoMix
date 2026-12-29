<div align="center">

# SPW AutoMix

Salt Player for Windows 双轨混音插件

[![下载插件](docs/buttons/download.svg)](https://github.com/Jethuit/SPW-AutoMix/releases/latest) [![使用文档](docs/buttons/guide.svg)](https://spw-automix-docs.pages.dev)

[\[反馈问题\]](https://github.com/Jethuit/SPW-AutoMix/issues) [\[QQ交流群\]](https://qm.qq.com/q/mrvvlUR1lK)

[![版本 v2.0.5](docs/badges/version.svg)](https://github.com/Jethuit/SPW-AutoMix/releases/latest) [![许可 MIT](docs/badges/license.svg)](LICENSE) [![QQ 群 1051086957](docs/badges/qq.svg)](https://qm.qq.com/q/mrvvlUR1lK)

</div>

![AutoMix 双轨编辑器，左侧显示两首歌的波形和过渡方案，右侧是播放队列](docs/images/automix-editor.png)

## 核心功能

| 功能 | 用法 |
| --- | --- |
| 本地自动过渡 | 用 J 或 [G 算法](docs/g-algorithm.md) 自动选择切点、对齐节拍，无需密钥。 |
| 双轨编辑 | 拖动波形调整进出点，微调音量曲线和低音交接，试听后保存。 |
| 自动匹配 | 优先使用已保存的过渡，没有可用方案时再从 AI 分析过的歌曲中挑选下一首。只调整播放队列，保留原歌单。 |
| AI 过渡 | 用 AI 分析两首歌的段落，试听并挑选不同的过渡方案。 |

## 快速上手

适用于 Windows x64。

1. **安装插件**　从 [Releases](https://github.com/Jethuit/SPW-AutoMix/releases/latest) 下载 `.spmod` 安装包，在 SPW「创意工坊」导入并启用。
2. **开启播放过渡**　在 SPW 播放设置中开启「Morvanium 智能过渡」。
3. **选择歌曲**　从左侧导航栏打开 AutoMix，在「队列」中单击一首歌。蓝色是当前歌曲，粉色是下一首。
4. **试听并保存**　点击两条波形之间的播放键。需要调整时拖动波形，满意后点击「保存」。方案只对当前播放顺序生效。

### 增强功能：使用 Gemini Embedding/Decision模型匹配歌曲或生成过渡

~~Google的免费额度很大方，多开几个项目并生成密钥即可享受非常够用的额度~~

从 [Google AI Studio 获取密钥](https://aistudio.google.com/apikey) 后，在 SPW「设置 → 创意工坊 → 模组管理 → AutoMix → 配置」中打开「Gemini 密钥管理」并添加密钥。

- **匹配歌曲**　点击右上角的音符图标（第一个）打开「向量曲库」，预览并确认批量分析。分析完成后，在「队列」中开启「自动匹配」。**分析过的越多，可供选择的匹配歌曲就越多。**
- **生成过渡**　点击右上角音符旁的算法切换图标（路线图标），选择 Gemini，在波形下方试听候选方案。无需先分析曲库。

自动分析和自动匹配各有独立开关。只关闭自动匹配时，已开启的自动分析仍会上传片段。关闭 SPW 的「Morvanium 智能过渡」可一起暂停自动过渡、自动匹配和曲库自动分析，手动操作不受影响。

---

## 从源码构建

构建前请安装 Python 3.12+、完整 JDK 25、Kotlin 编译器和 Salt Player for Windows。构建会使用 ProGuard 裁剪随包的 UI 依赖。

编译推理 Worker 需要 LLVM-MinGW 20261117（UCRT、x86_64）。可用 `AUTOMIX_BEAT_LLVM_BIN` 指向它的 `bin/` 目录。

在仓库根目录运行

```powershell
py -3 tools/build_plugin.py
```

默认输出到 `build/libs/`，可用 `--output-dir` 指定目录。

构建使用经过验证的 `beat_this_small0_fp16_weights.onnx`。模型位于 `build/beat-eval/models/`，也可放在 `build/runtime-downloads/`。从权重重新生成时，先用 [`export_and_verify.py`](tools/beat_eval/export_and_verify.py) 导出 FP32 ONNX，再用 [`pack_small0_fp16.py`](tools/beat_eval/pack_small0_fp16.py) 压缩权重并核对拍点峰值。

## 致谢与许可证

### 致谢

- 感谢 [@GaBoron](https://github.com/GaBoron) 通过 [PR #1](https://github.com/Jethuit/SPW-AutoMix/pull/1) 和 [PR #2](https://github.com/Jethuit/SPW-AutoMix/pull/2) 贡献 G 算法、逐拍保调变速、队列操作与跟随播放等功能。
- 宿主界面接入方式参考了 [SPW Listen Stats](plugin/resources/META-INF/LICENSE-SPW-Listen-Stats)，部分结构规则源自 [SPW-Lyrics](plugin/resources/META-INF/LICENSE-SPW-Lyrics)，两者均为 MIT 许可并随安装包提供。

### 许可证

- AutoMix 自有代码采用 [MIT 许可证](LICENSE)。
- 第三方组件保留各自许可声明：[Beat This!](plugin/resources/META-INF/LICENSE-Beat-This) [SPW Listen Stats](plugin/resources/META-INF/LICENSE-SPW-Listen-Stats) [SPW-Lyrics](plugin/resources/META-INF/LICENSE-SPW-Lyrics) [SaltUI](plugin/resources/META-INF/LICENSE-SaltUI) [Material Symbols](plugin/resources/META-INF/LICENSE-Material-Symbols) [Compose 索引工具](tools/LICENSE-RestoreComposeIndex)。
