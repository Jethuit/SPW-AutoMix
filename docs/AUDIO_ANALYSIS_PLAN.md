# SPW AutoMix 音频分析优化方案与工程约束

> **日期：** 2026-11-29　|　**基线版本：** v0.4.0（`9f94648`）　|　**目标范围：** 第一阶段（音频分析准确性提升）

## 1. 核心目标与边界

- **优先修“耳朵”，暂不动 J/G 规划算法**：冻结当前 J算法（`DspPlanning`）和 G算法（`SpotifyMixPlanning`）的核心决策逻辑，优先提升音频分析（拍点、强拍、局部速度、无拍区间）的准确度。
- **混合引擎原则**：用轻量神经网络处理复杂节奏与音乐语义，用现有 Kotlin DSP 处理精确物理特征（毫秒级瞬态微调、响度、频谱与能量）；保留现有 UI、解码、缓存与队列管理资产。
- **已知宿主边界**：SPW 当前过渡链在插件自定义计划下固定原速并播（速率 `1.0`），分析升级能显著改善切点、强拍对齐、避开无拍区/人声冲突和短过渡判断，但无法让速度差很大的两首歌长时间同步叠播。
- **全曲风覆盖**：需同时兼顾电子舞曲（EDM/House/Techno）、华语/欧美流行与 R&B、ACG/J-Pop/Vocaloid（高 BPM、中途抽拍/转调、器乐密集）以及摇滚/现场 Live（真实鼓手局部变速）。

## 2. 模块优先级与技术选型

| 优先级 | 分析模块 | 推荐方案 |
| --- | --- | --- |
| P0 | Beat / Downbeat / 局部 BPM | `Beat This! small0`（约 2M 参数、8.1 MB 权重），保留 50 fps 激活概率，逐拍推导局部速度，保留半/倍速与拍号不确定性 |
| P0 | 拍网连续性与毫秒级精修 | Kotlin DSP `kickFlux / snareFlux`（5.8 ms 步长）对模型峰值做 ±25 ms 瞬态微调 + 轻量一维 DP 连续性校验（稳态段防漏拍/跳强拍，保留真实变速、抽拍与无拍区间） |
| P1 | 人声活动检测（SVAD） | 拍网验收通过后，在 40 MB 预算内优先评估引入 1–3 MB 级轻量歌声检测模型，替代 `DspMixFeatures.kt` 当前的 `280..2400 Hz` 谐波代理 |
| P1 | 局部调性与段落边界 | 在不增包体前提下将 `DspTonality.kt` 扩展为首段/尾段局部调性；段界先以自相似矩阵、音色与和声变化为主（不默认引入依赖 Demucs 的 All-In-One） |
| P2 | 响度、频谱、峰值 | 保留现有 Kotlin DSP，校验 BS.1770 响度与 True Peak 对齐 |

## 3. 仓库级强制工程与架构约束

### 3.1 包体体积、离线运行与版本规范
- **离线包硬上限 ≤ 40 MB**（目标控制在 **22–30 MB**）：包含现有插件与精简 FFmpeg（约 7.64 MiB）+ 轻量模型 + 推理运行环境。
- **完全离线、开箱即用**：禁止要求联网按需下载，禁止打包 Python / PyTorch，禁止默认引入 Demucs。
- **版本不覆盖**：遵守 [AGENT.md](../AGENT.md)，严禁覆盖已发布的 `v0.4.0` 安装包或标签；开发测试构建使用 `0.4.1-dev.1`、`0.4.1-dev.2`（`--system-runtime` 带 `.lite` 后缀）。

### 3.2 进程隔离推理与生命周期
- **进程外原生 Worker（避免 JVM JNI 风险）**：优先采用与现有 `ffmpeg.exe` 同构的独立原生子进程（打包进 `automix-runtime.zip`，复用 [PortableRuntime.kt](../plugin/src/PortableRuntime.kt) 的 SHA-256 解包校验与 [DspPcm.kt](../plugin/src/DspPcm.kt) 风格的管道取消控制），避免在 SPW 插件热重载时因 JNI `System.load()` 触发 `UnsatisfiedLinkError` 或 native 异常拖垮宿主。
- **按需启动、批量复用、空闲退出**：批量扫歌单或连续分析期间常驻复用以消除单曲冷启动开销，空闲超时自动退出释放内存；收到中断信号可立即强杀取消。
- **平滑回退**：模型进程不可用、超时或推理失败时自动回退至现有 Kotlin `DspTempo`，确保播放与编辑链零回归。

### 3.3 统一时间轴与长音频内存控制
- **单次解码共享源时间轴**：复用现有 [DspAnalysis.kt](../plugin/src/DspAnalysis.kt) 的 `22,050 Hz` 单声道 FFmpeg 解码流（`PROFILE_RATE = 22050`），由纯 Kotlin（复用 `DspFft.kt`）计算 `Beat This!` 所需的 `n_fft=1024, hop=441 (50 fps), n_mels=128, f_min=30, f_max=11000, slaney, power=1, log1p(1000 * mel)` Log-Mel 频谱，无需二次解码，也不将 STFT 塞入 ONNX 计算图。
- **固定滑窗分块推理**：最长 15 分钟音频必须按固定窗口（如 30 秒 / `chunk_size=1500` 帧 + 边界重叠融合）分块推理，严禁整曲直接送入 Transformer 导致注意力内存暴涨。
- **首尾优先预留**：若纯 CPU 整曲推理耗时偏高（例如 4 分钟曲目 > 3–5 秒），需评估编辑页打开曲对时「优先算 A 尾段 + B 首段快速出图，后台补全整曲」的渐进策略。

### 3.4 修复现有代码的两处耦合与缓存策略
1. **解耦特征时间网格与真实拍点**：[DspMixFeatures.kt](../plugin/src/DspMixFeatures.kt) 目前直接用 `profile.beats` 作为特征分桶边界，且 [DspTrackCache.kt](../plugin/src/DspTrackCache.kt) 强制校验 `profile.beats.contentEquals(times)`。保留无拍前奏/尾奏时，必须将特征采样网格 `times`（无拍区按约 `0.5 s` 补均匀锚点）与真实可对齐 `beats / downbeats` 解耦。
2. **向 J/G 提供首尾局部 BPM**：[DspPlanning.kt](../plugin/src/DspPlanning.kt) 与 [SpotifyMixPlanning.kt](../plugin/src/SpotifyMixPlanning.kt) 依赖单一 `profile.bpm` 算小节时长与准入阈值。适配层需额外提供 Intro 候选区与 Outro 候选区的局部有效 BPM，避免变速曲被准入检查误杀。
3. **增量缓存不作废旧波形**：新节拍分析结果（原始模型输出 + 融合修正结果）使用独立版本缓存（如 `.beat-v1.json` / `analysis-wave-v6`），不作废用户已生成的波形缓存文件，方便随时 A/B 对照和回滚。

## 4. 第一阶段实施路线与验收标准

| 阶段 | 实施内容 | 验收通过条件 |
| --- | --- | --- |
| 1. 基线导出 | 冻结 J/G；搭建 Kotlin 基线导出器，统一用内置 `ffmpeg` 解码 `22,050 Hz f32le` 音频，导出现有 `DspTempo` 结果 | 结果可复现，零解码偏移 |
| 2. 模型对照 | 独立原型对比 `DspTempo`、`Beat This! small0`（PyTorch / ONNX）与可选 `final0` 上界，输出逐曲、逐曲风与出入点误差报告 | 得到全曲风精度、半/倍速错误率、±20/35/70 ms 误差及 CPU 耗时/内存数据 |
| 3. 混合融合 | 实现 Kotlin Log-Mel 前端 + 50 fps 激活后处理（瞬态微调 + 轻量 DP 连续性校验 + 无拍区间保留） | 相对旧 DSP 明显降低拍网与强拍错误，且规律电子乐无退化 |
| 4. 轻量部署 | 实测 `small0` ONNX（FP32/FP16）导出、数值一致性、精简原生 Worker（精简 ORT / Rust `rten`）包体与 CPU 速度 | 输出与 PyTorch 基准一致；完整离线 `.spmod` ≤ 40 MB；耗时与内存可控 |
| 5. 插件集成 | 增量版本缓存、进程隔离 Worker、失败回退、适配层接入 J/G | SPW 实机稳定运行，旧功能与播放链零回归，真实曲库试听验证通过 |

### 评测硬规则
- **统一解码源**：对比旧 DSP、PyTorch、ONNX 与标注真值时，必须共用同一份由 AutoMix `ffmpeg` 解码的 `22,050 Hz f32le` 音频，消除 MP3 首帧延迟差异（20–50 ms）。
- **DJ 混音导向指标**：除论文常用的 ±70 ms Beat/Downbeat F1 与 CMLt/AMLt 外，必须加报 **±20 ms / ±35 ms 精细命中率**、**绝对误差 P50 / P90**、**半/倍速错误率**、**前 45 秒 + 后 60 秒出入点专项准确率**，以及 **单曲 CPU 耗时与峰值内存**。
- **验收门禁**：轻量方案在相同输入下明显降低实际拍网与强拍错误、不引入系统性退化，且满足 ≤ 40 MB 离线包预算与可接受 CPU 速度，方可合入插件默认分析器。
