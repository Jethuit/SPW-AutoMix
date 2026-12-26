# SPW AutoMix — `gemini-decision-1` 转场决策增强需求规格

## 1. 目标与定位

在保留现有本地离线分析（传统 DSP / `Beat This! small0`）与双规划算法（J算法 / G算法）作为默认底座的前提下，引入 Google AI Studio 的 **`gemini-decision-1`（Decisions API）** 作为**手动按需触发的云端听感决策增强**，解决纯数值阈值规则难以听懂曲式段落、情绪跨度、人声/器乐主旋律冲突及本地打分偏见的问题。

---

## 2. 端到端数据流

```mermaid
flowchart TD
    A["用户在编辑器点击「AI 决策」"] --> B{"本地 SQLite 是否已有该曲对缓存？"}
    B -- "命中（且非强制重算）" --> G["应用到编辑器（支持 Undo）并展示分析依据"]
    B -- "未命中 / 点击强制刷新" --> C["有效边界检测与音频切片\nA 轨尾段 60~90s + B 轨前段 60~90s"]
    C --> D["Windows Media Foundation 编码\n24~32 kbps 单声道 AAC/MP3（失败回退低采样率 WAV）"]
    D --> E["全段均匀乐句候选采样（各 10~15 个点）\n+ 曲目元数据与拍网状态组装"]
    E --> F["POST /v1beta/decisions\ngemini-decision-1 单次并行决策"]
    F --> H["本地拍点吸附、时长合法性校验与低置信度回退"]
    H --> I["写入本地缓存（按曲对绑定）"]
    I --> G
```

---

## 3. 核心功能需求

### 3.1 音频切片与低流量编码
- **有效边界裁剪**：先基于本地已计算的响度/波形包络剔除首尾静音与超长空白（常见于 CD 抓轨与 OST），定位有效音频起止点。
- **动态切片范围**：
  - **A 轨（退出曲）**：从有效结尾向前截取 `min(90s, 有效曲长 × 65%)`（常规曲目约 60–90 秒），优先对齐小节边界；候选退出点限制在全曲后半段，防止刚播几秒即切歌。
  - **B 轨（进入曲）**：从有效开头向后截取 `min(90s, 有效曲长 × 65%)`（常规曲目约 60–90 秒），优先对齐小节边界；候选进入点限制在全曲前半段，防止跳过大半首。
- **系统原生压缩**：
  - 调用 Windows 自带 **Media Foundation** 将两段切片编码为 **24–32 kbps 单声道 AAC（`audio/aac` / `audio/mp4`）或 MP3（`audio/mp3`）**，单次请求两段合计体积控制在 **~500–650 KB**，不增加 `.spmod` 安装包体积。
  - **异常回退**：若当前系统缺少对应编码器或编码失败，自动回退为低采样率单声道 PCM WAV（`audio/wav`）。

### 3.2 候选切点采样（消除本地打分偏见）
不再仅取本地算法排名前几的候选，而是在上传的切片区间内铺开覆盖全段的候选列表（带切片内相对时间与原曲绝对时间）：
- **有稳定拍网曲目**（`bpmConfidence >= 0.35` 且拍点充足）：按**每 4 小节（或乐句边界）**均匀提取 **10–15 个强拍点**，分别构成 A 轨退出候选集与 B 轨进入候选集。
- **无稳定鼓点 / 自由节奏纯音乐**（`bpmConfidence < 0.35`）：自动退化为**每 5–6 秒均匀采样 + 能量/段落突变点**提取 **10–15 个候选点**，并在输入上下文中标记“无稳定鼓点”。

### 3.3 `gemini-decision-1` 单次并行决策设计
向 `POST https://generativelanguage.googleapis.com/v1beta/decisions` 发送一次请求（0 输出 token）：

- **输入（`input`）**：
  1. A 轨切片音频（Base64 inline audio）
  2. B 轨切片音频（Base64 inline audio）
  3. 结构化文本摘要：A/B 歌名、歌手、曲长、局部与全局 BPM、BPM 比值及是否满足对拍条件（引用 [Plan.kt](../plugin/src/Plan.kt#L539-L551) 的 `canAlignBeatMatch`）、Camelot 调性、LUFS 响度，以及 A/B 各自编号的候选时间点列表。

- **并行问题（`questions`）**：

| 问题 Key | 类型 | 选项范围 / 含义 | 用途与本地映射 |
| :--- | :--- | :--- | :--- |
| `cue_a` | `choice` | A 轨切片内的 10–15 个候选退出点 | 选出听感最自然、不腰斩主旋律/副歌的退出位置 |
| `cue_b` | `choice` | B 轨切片内的 10–15 个候选进入点 | 选出前奏铺垫或情绪衔接最顺畅的进入位置 |
| `has_vocal_a` | `noul` | A 轨所选退出段是否包含人声演唱 | 区分人声曲与纯音乐，辅助解释与过渡策略 |
| `has_vocal_b` | `noul` | B 轨所选进入段是否包含人声演唱 | 区分人声曲与纯音乐，辅助解释与过渡策略 |
| `melody_clash` | `noul` | 两段叠放时，**人声或器乐主旋律**（钢琴、弦乐、Lead 等）是否明显打架 | 纯音乐与人声曲通用的冲突保护开关 |
| `preset` | `choice` | [Plan.kt](../plugin/src/Plan.kt#L607-L618) 内置预设（`fade`、`rise`、`mix`、`swell`、`blend`、`cut`、`melt`、`surge`、`linger`） | 确定整体过渡风格基调 |
| `bars` | `choice` | `1` / `2` / `4` / `8` / `12` / `16` 小节 | 确定过渡时长 `plan.bars` |
| `volume_mode` | `choice` | [Plan.kt](../plugin/src/Plan.kt#L592-L606) 音量曲线（如 `smooth`、`mix-power`、`duck-bed`、`dip-cut`、`slow-melt` 等） | 允许在预设基础上微调更贴合冲突情况的音量包络 |
| `eq_mode` | `choice` | 当前宿主实播支持的均衡策略（`none`、`bass-swap`、`bass-blend`、`bass-gap` 等） | 映射 `plan.eq` 与 `plan.bass` |
| `filter_mode` | `choice` | 当前宿主实播支持的滤波策略（`none`、`low-out`、`low-out-full` 等，结合 `liveHighPass`） | 映射 `plan.filter` |
| `effect_mode` | `choice` | 当前宿主实播支持的效果（`none`、同步回声、以及 `liveReverb` 开启时的混响） | 映射 `plan.effect` |

### 3.4 本地后处理与安全约束
1. **精确对拍吸附**：有稳定拍网时，将选出的 `cue_a`、`cue_b` 吸附到最近的强拍/拍点网格并保持 `snap = true`；无稳定鼓点纯音乐则允许非强拍时间点并偏向柔和淡化/余韵方案。
2. **BPM 失配保护**：若两曲不满足 `Plan.canAlignBeatMatch`（BPM 差距大且非倍半速），禁止套用长小节双轨满音量节奏硬叠，自动约束为短过渡、淡化、滤波切出或余韵/瞬切。
3. **剩余时长与小节数冲突校验**：若所选 `cue_a` 距离有效结尾不足以容纳所选 `bars`（或无法通过 [Plan.kt](../plugin/src/Plan.kt#L460-L472) 的 `window()` 校验），自动将 `cue_a` 向前顺移整数小节或逐级缩减 `bars`，确保过渡不被截断。
4. **置信度保护**：对单项决策置信度偏低的结果，自动回退采用所选 `preset` 的默认参数或本地算法推荐值；当 `melody_clash` 高概率为真时，避免 `full-overlap` 无滤波硬叠。
5. **实播兼容性过滤**：仅在宿主已启用 `liveHighPass` / `liveThreeBand` / `liveReverb` 时才向模型开放对应高通/三频段/混响细项，避免生成“仅试听有效、实播不生效”的参数。

---

## 4. 配置、缓存与 UI 交互

### 4.1 插件配置（极简）
- 在插件设置与 `ConfigHelper`（`settings.json`）中仅新增 **`gemini.apiKey`** 一项。
- 固定请求官方端点 `https://generativelanguage.googleapis.com/v1beta/decisions`，默认复用系统代理，不在任何日志或错误提示中回显 API Key。

### 4.2 本地持久化缓存
- 在本地 SQLite 库中按曲对标识（关联曲目路径/指纹与音频修改时间）缓存 AI 决策产出的 `Plan` 与中文“分析依据”。
- 同一曲对再次点击「AI 决策」时直接读取本地缓存（**0 流量、瞬时响应**）；提供**强制重新决策**入口以主动刷新缓存。

### 4.3 编辑器交互与防串台
- **入口位置**：在 [EditorTransitionControls.kt](../plugin/src/EditorTransitionControls.kt#L85-L99)「过渡预设」标题行右侧（「分析依据」旁）增加 **「AI 决策」** 按钮（已有缓存时显示可重算的刷新入口）。
- **未配置引导**：未填写 API Key 时点击，提示前往插件配置页填写。
- **状态与可撤销**：请求期间显示加载状态并防止重复并发点击；结果返回后作为一次标准编辑器变更写入 [TransitionEditHistory.kt](../plugin/src/TransitionEditHistory.kt)，**支持随时 Undo / Redo**，且**不自动覆盖「已保存」方案**，由用户试听满意后手动点击「保存」。
- **切歌防串台**：每次请求绑定发起时的曲对标识；若等待期间用户切换到其他曲对，返回结果仅静默写入原曲对缓存，绝不污染当前正在编辑的曲对。
- **可解释性**：自动更新「分析依据」文案（如：`Gemini 决策 · 选点 A 03:18 → B 00:08（4 小节），纯音乐/无主旋律冲突，推荐「渐融」+ 平滑换低音`）。

---

## 5. 版本与实现约束
- 网络层与 [AutoMixReleaseUpdate.kt](../plugin/src/AutoMixReleaseUpdate.kt) 一致，复用 JDK 标准网络库与 `kotlinx.serialization.json`，不引入重型第三方 SDK。
- 单文件代码体量保持清晰模块化（音频切片与编码、API 客户端、决策构建与后处理、缓存与 UI 解耦）。
- 开发构建包统一使用带 `-dev` 后缀的未发布开发版本号，不覆盖任何已发布版本。
