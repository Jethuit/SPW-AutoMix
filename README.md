<div align="center">

# SPW AutoMix

**为 Salt Player for Windows 打造的双轨 DJ 转场编辑器与自动混音插件**

自动选点 · 对拍与低音交接 · 队列智能重排 · 原生 SaltUI 材质融合

[![Release](https://img.shields.io/github/v/release/Jethuit/SPW-AutoMix?style=flat-square&label=Release&color=2563EB)](https://github.com/Jethuit/SPW-AutoMix/releases)
![Platform](https://img.shields.io/badge/Platform-Windows%20x64-334155?style=flat-square)
![Host](https://img.shields.io/badge/Salt%20Player-1.19.3%2B-0284C7?style=flat-square)
[![License](https://img.shields.io/badge/License-MIT-0F766E?style=flat-square)](LICENSE)

[**下载安装包（.spmod）**](https://github.com/Jethuit/SPW-AutoMix/releases) · [v0.5.0 更新说明](docs/releases/v0.5.0.md) · [反馈问题](https://github.com/Jethuit/SPW-AutoMix/issues)

</div>

<div align="center">

![SPW AutoMix 双轨编辑器（亚克力材质与歌单视图）](docs/images/preview-acrylic.jpg)

| 队列视图与智能重排 | 已保存过渡方案 |
| :---: | :---: |
| ![队列视图与智能重排](docs/images/preview-queue.jpg) | ![已保存过渡方案](docs/images/preview-saved.jpg) |

</div>

## 核心特性

- **双规划算法 + 可选 AI 节拍引擎**：规划层支持原版 **J算法** 与 Spotify Mix 风格的 **G算法**（逐拍多特征与短时响度评估）；分析层默认使用低开销的 **传统算法**，也可一键切换至离线内置的 **AI 算法（Beat This! `small0`）** 获取更精准的拍点、强拍与局部 Intro/Outro BPM。
- **全实播过渡预设与实时 BASS_FX**：内置 10 套可实播过渡预设（淡化、上升、混音、起伏、融入、瞬切、渐融、涌升、余韵、无过渡），实播链路支持高通/低通、三频段均衡、节拍同步回声与 Freeverb 混响；过渡长度覆盖 1 至 16 小节。
- **双轨波形编辑器**：上下同屏呈现退出曲（A 轨）与进入曲（B 轨）的三频波形、四角进出点时间、BPM、Camelot 调性（如 `C♯m · 12A`）及小节强拍；拖动波形即可改切点，点击下方三频圆点可按浅色 / 深色主题分别自定义波形配色。
- **所听即所得的无缝接管**：试听自动将双轨响度匹配至 −14 LUFS；实际切歌按 **手动保存方案 → 后台自动推荐 → 原速匹配回退** 的优先级无缝接管。
- **队列智能重排、插队与歌单预分析**：保留已播与当前播放曲目，按 BPM、调性与衔接连贯性自动重排后续播放队列；支持一键「添加到下一首」与歌单预扫描缓存。
- **原生 SaltUI 体验**：自动跟随 SPW 的明暗主题及亚克力、云母、壁纸材质；支持跟随播放、拖拽调序与一键定位当前曲目。

## 安装与启用

> 运行环境：**Windows x64** · **Salt Player for Windows**（已在 **1.19.3** 验证）· 安装包内置 FFmpeg 与 `Beat This! small0` 本地推理环境，**开箱即用、完全离线**。

1. 前往 [Releases](https://github.com/Jethuit/SPW-AutoMix/releases) 下载 `SPW-AutoMix-v*.spmod`，在 SPW 的 **创意工坊** 中导入。
2. 授予两项权限并启用插件：
   - **曲库读取**：读取本地歌曲与歌单信息。
   - **类变换**：让 SPW 在切歌时采用 AutoMix 的转场方案。
3. 在 SPW 播放设置中开启 **Morvanium智能过渡**。
4. 从左侧导航栏打开 **AutoMix**（或在插件配置页点击「打开 AutoMix」）。

> [!IMPORTANT]
> 必须开启 SPW 的 **Morvanium智能过渡**，AutoMix 才会接管实际切歌；未开启时仅可在编辑器内试听。可在插件配置页的「播放接入状态」查看当前接管状态。

## 使用指南

### 选曲与试听
- 在右侧 **队列** 或 **歌单** 中点击两首歌之间的转场胶囊，或开启算法行右侧的 **跟随播放** 自动追踪正在播放的曲对（手动修改后会自动锁定当前曲对）。
- 预设选择 **自动**，点击两条波形中间的播放按钮即可试听过渡效果。

### 微调与保存
- **调整切点**：拖动上方 A 轨调整退出点，拖动下方 B 轨调整进入点；开启 **拍点磁吸** 会自动对齐小节首拍与拍点。
- **微调参数**：可切换 10 套过渡预设，或调节过渡长度（1 / 2 / 4 / 8 / 12 / 16 小节）、音量曲线、均衡器（低音交接 / 三频段）、滤波与效果（混响 / 回声）；鼠标悬停在菜单选项上时，波形会实时预览曲线。
- **保存与删除**：点击 **保存** 仅作用于当前定向曲对（A → B）；如需删除已保存方案，在右侧 **已保存** 页签中右键删除。

### 队列、歌单与更新
- **智能重排**：在 **队列** 页签点击 **智能重排**，按当前所选规划算法（J算法 / G算法）优化后续曲目顺序。
- **仅扫描**：在 **歌单** 页签选择歌单并点击 **仅扫描**，提前写入本地分析缓存以加快浏览与编辑。
- **快捷交互**：列表支持双击播放、悬停序号一键「添加到下一首」（已保存页签支持右键添加）、拖动右侧手柄调序、单击选择相邻转场，以及点击右下角定位按钮滚回当前播放曲目。
- **算法与版本**：右上角工具栏可切换规划算法、音频分析算法（传统 / AI）并打开「关于」管理更新检查（默认每日自动检查一次）。

## 常见问题

- **切歌时没有用上 AutoMix？**
  检查是否已授予「类变换」权限并开启 SPW 的「Morvanium智能过渡」，在插件配置页的「播放接入状态」可确认接管状态。若切歌前进度已超过设定切点，将进度条略微回拖即可触发。
- **歌曲显示「调性未知」？**
  调性识别置信度不足时不会强行标注，不影响自动规划与实际转场。
- **部分歌曲在扫描时被跳过？**
  单曲首次音频分析上限为 15 分钟，超长音频会自动跳过；已有的有效分析缓存仍会正常复用。
- **分析缓存保存在哪里？**
  位于插件配置目录下的 `analysis/` 文件夹，删除后会在下次使用时自动重新分析。

## 从源码构建

### 环境要求
- **基础依赖**：Python 3.12+，本机已安装 Salt Player for Windows（用于读取宿主编译接口）。
- **离线完整版额外依赖**：MSYS2（含 GNU Make、NASM）与 LLVM-MinGW 20261117（UCRT、x86_64），可通过 `AUTOMIX_FFMPEG_BASH` 和 `AUTOMIX_FFMPEG_LLVM_BIN` 指定对应路径。

### 构建命令

```powershell
# 正式离线版：内置校验后的 FFmpeg，可完全离线使用
py -3 tools/build_plugin.py

# 开发轻量版：调用本机 FFmpeg，适合日常调试
py -3 tools/build_plugin.py --system-runtime
```

### 产物说明
- 默认输出到 `build/libs/`，可通过 `--output-dir` 指定输出目录。
- 仅在内置 FFmpeg 源码或构建配方变更时，才需附加 `--ffmpeg-source` 生成新的 `-FFmpeg-source.zip`（包含上游源码压缩包与构建配方）。
- 轻量版文件名带 `.lite` 后缀，运行时从 SPW 进程的 `PATH` 查找 FFmpeg，也可通过环境变量 `AUTOMIX_FFMPEG` 指定路径（修改后需重启 SPW）。

## 项目结构

```text
plugin/src/
  Dsp*.kt, Spotify*.kt, MixLoudness.kt    音频解码、拍点/调性/响度分析、J/G 双算法规划与试听渲染
  Host*.kt, SidebarNav.kt                 SPW 宿主对接（播放接管、队列、歌单、导航与材质主题）
  Editor.kt, WaveformColorPicker.kt       双轨波形编辑器、三频调色与右侧播放列表
  QueueReordering.kt, Plan.kt             队列智能重排与曲对方案持久化
plugin/resources/                         插件配置页与第三方许可文件
tools/                                    插件打包与 FFmpeg 离线运行时构建脚本
tests/                                    自动选点与规划回归测试
docs/                                     产品需求、技术设计与各版本发布说明
```

延伸文档：[产品需求](docs/REQUIREMENTS.md) · [技术设计](docs/AUTOMIX_DESIGN.md) · [插件历史记录](plugin/README.md)

## 致谢

- 特别感谢 [@GaBoron](https://github.com/GaBoron) 通过 [PR #1](https://github.com/Jethuit/SPW-AutoMix/pull/1) 贡献 Spotify Mix 风格规划算法（G算法）、队列智能重排与跟随播放等核心能力。
- 宿主界面接入方式参考了 [SPW Listen Stats](plugin/resources/META-INF/LICENSE-SPW-Listen-Stats)，部分结构规则源自 [SPW-Lyrics](plugin/resources/META-INF/LICENSE-SPW-Lyrics)，两者均为 MIT 许可并随安装包提供。

## 许可证

- AutoMix 自有代码采用 [MIT 许可证](LICENSE)。
- 第三方组件保留各自许可声明：[Beat This!](plugin/resources/META-INF/LICENSE-Beat-This) · [SPW Listen Stats](plugin/resources/META-INF/LICENSE-SPW-Listen-Stats) · [SPW-Lyrics](plugin/resources/META-INF/LICENSE-SPW-Lyrics) · [SaltUI](plugin/resources/META-INF/LICENSE-SaltUI) · [Material Symbols](plugin/resources/META-INF/LICENSE-Material-Symbols) · [Compose 索引工具](tools/LICENSE-RestoreComposeIndex)。
- 离线包内置的 FFmpeg 以独立子进程运行，采用 LGPL v2.1 或更高版本许可：[构建配方](tools/build_ffmpeg.sh) · [上游源码](https://github.com/FFmpeg/FFmpeg/tree/946fcce07b) · [已发布源码归档包（v0.4.0）](https://github.com/Jethuit/SPW-AutoMix/releases/download/v0.4.0/SPW-AutoMix-v0.4.0-FFmpeg-source.zip)。
