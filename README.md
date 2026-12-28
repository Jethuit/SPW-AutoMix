# SPW AutoMix

SPW AutoMix 是 Salt Player for Windows（SPW）的双轨混音插件。你可以让插件自动衔接相邻两首歌，也可以拖动波形调整切点，试听后保存。用本地算法就能完成这些操作，无需 Gemini 密钥。

[下载安装包](https://github.com/Jethuit/SPW-AutoMix/releases) [v2.0.2 更新说明](docs/releases/v2.0.2.md) [反馈问题](https://github.com/Jethuit/SPW-AutoMix/issues)

![AutoMix 双轨编辑器，左侧显示两首歌的波形和过渡方案，右侧是播放队列](docs/images/automix-editor.png)

## 安装与启用

适用于 Windows x64。AutoMix v2.0.2 使用 SPW 1.21.0 构建。

1. 从 [Releases](https://github.com/Jethuit/SPW-AutoMix/releases) 下载 `.spmod` 安装包，在 SPW 的「创意工坊」中导入。
2. 授予「曲库读取」和「类变换」权限，启用插件。
3. 在 SPW 播放设置中开启「Morvanium智能过渡」。**关闭时只能在编辑器里试听，实际切歌不会使用 AutoMix。**
4. 从左侧导航栏进入 AutoMix，或在模组配置页点击「打开 AutoMix」。

## 试听并保存过渡

1. 在右侧「队列」或「歌单」中单击一首歌。上方 A 轨是这首歌，下方 B 轨是下一首。只想换 B 轨时，点击右上角的放大镜，搜索并选择歌曲。
2. 点击工具栏的路线图标，选择 J 或 [G 算法](docs/g-algorithm.md)。点击两条波形之间的播放键，试听自动生成的过渡。
3. 拖动 A 轨调整退出点，拖动 B 轨调整进入点。打开「拍点磁吸」可对齐拍点。也可以切换过渡预设，微调过渡长度、音量曲线和低音交接。
4. 点击波形右下角的「保存」。已有方案时，点击「确认覆盖」。播放时优先使用已保存的方案，A → B 和 B → A 需要分别保存。

## 使用 Gemini（可选）

曲库分析、自动匹配和 AI 过渡可以分别开启。想让插件选下一首，先分析歌曲。只想为选好的两首歌生成过渡，可以直接使用 AI 过渡。

在线分析会向 Google 发送音频片段，请只分析有权上传的音乐。从 [Google AI Studio 获取密钥](https://aistudio.google.com/apikey) 后，打开 SPW「设置 → 创意工坊 → 模组管理」，点击 AutoMix，进入「配置 → Gemini 密钥管理」，展开「Gemini API Key」并添加密钥。密钥由当前 Windows 账户加密保存在本机。

### 分析曲库

点击右上角叠放的音符图标，打开「向量曲库」。在「批量分析」中选择数量，点击「预览分析列表」，核对歌曲、请求次数和流量后确认上传。确认后可以切歌或关闭编辑器。

如果想边听边分析，在「自动分析」中开启「播放时分析」，选择分析范围并保存设置。**关闭自动匹配后，已开启的自动分析仍会上传片段。**

Gemini Embedding 2 每首歌最多分析4段，每段最多20秒，只补缺失的片段。自动分析默认每天最多请求800次，每段计1次，失败也计入。可在「模组配置 → 向量曲库」查看用量和调整上限。本机上限按本机日期重置，手动分析和 AI 过渡另计。[Google 项目限额](https://aistudio.google.com/rate-limit?timeRange=last-1-day)单独计算。

### 选择下一首

歌曲的开头和结尾都分析完后，就能参与匹配。

- 手动选歌时，打开「匹配」，点击推荐歌曲替换 B 轨。「综合推荐」中，整体风格和首尾衔接各占50%。
- 想让插件选歌，在「队列」中开启「自动匹配」。插件只调整播放队列，保留原歌单。手动指定的下一首和当前曲对的有效保存方案优先。

### 生成 AI 过渡

将「过渡算法」切换到 Gemini，在波形下方选择候选方案并试听。展开「详情」可查看切点和分析来源。想保留 A 轨、重新挑选 B 轨，点击「换一首」，换好后可撤回。

Gemini Decision 2 每次比较两段音频，每首各取最多28秒。「只分析首尾」比较1组，「允许跨段」最多比较4组。自动过渡遇到限流时可能换用其他密钥重试，产生额外请求和费用。

「模组配置 → Gemini 自动过渡」中的「自动生成 AI 过渡」默认开启。关闭后仍可复用已有方案和分析结果，数据不足时回退到 G 算法。手动生成不受这个开关影响。

## 常见问题

**试听正常，实际切歌却没用上过渡？**

检查「类变换」权限和「Morvanium智能过渡」开关。在「模组配置 → 其他 → 播放接入状态」查看接入情况，也可以从这里打开诊断日志目录。

**分析中断后怎么继续？**

网络异常或 API 限流时，先检查网络、密钥和项目额度。手动批次在右侧栏点击「继续分析」，自动分析在「向量曲库 → 自动分析」中继续。停止任务或停用插件后，需要重新选择批次。

**怎么备份方案或清理缓存？**

打开右上角的「数据管理」。导出的 JSON 包含歌曲路径，请保存在插件目录之外，分享前检查路径。「清空分析缓存」会终止分析任务，保留已保存的过渡、设置、密钥和源音频。

## 从源码构建

构建前请安装 Python 3.12+、完整 JDK 25、Kotlin 编译器及本机安装的 Salt Player for Windows。构建会使用 ProGuard 裁剪随包的 UI 依赖。

编译推理 Worker 需要 LLVM-MinGW 20261117（UCRT、x86_64）。可用 `AUTOMIX_BEAT_LLVM_BIN` 指向它的 `bin/` 目录。

在仓库根目录运行

```powershell
py -3 tools/build_plugin.py
```

默认输出到 `build/libs/`，可用 `--output-dir` 指定目录。

构建使用经过验证的 `beat_this_small0_fp16_weights.onnx`。模型位于 `build/beat-eval/models/`，也可放在 `build/runtime-downloads/`。从权重重新生成时，先用 [`export_and_verify.py`](tools/beat_eval/export_and_verify.py) 导出 FP32 ONNX，再用 [`pack_small0_fp16.py`](tools/beat_eval/pack_small0_fp16.py) 压缩权重并核对拍点峰值。

## 致谢

- 感谢 [@GaBoron](https://github.com/GaBoron) 通过 [PR #1](https://github.com/Jethuit/SPW-AutoMix/pull/1) 和 [PR #2](https://github.com/Jethuit/SPW-AutoMix/pull/2) 贡献 G 算法、逐拍保调变速、队列操作与跟随播放等功能。
- 宿主界面接入方式参考了 [SPW Listen Stats](plugin/resources/META-INF/LICENSE-SPW-Listen-Stats)，部分结构规则源自 [SPW-Lyrics](plugin/resources/META-INF/LICENSE-SPW-Lyrics)，两者均为 MIT 许可并随安装包提供。

## 许可证

- AutoMix 自有代码采用 [MIT 许可证](LICENSE)。
- 第三方组件保留各自许可声明：[Beat This!](plugin/resources/META-INF/LICENSE-Beat-This) [SPW Listen Stats](plugin/resources/META-INF/LICENSE-SPW-Listen-Stats) [SPW-Lyrics](plugin/resources/META-INF/LICENSE-SPW-Lyrics) [SaltUI](plugin/resources/META-INF/LICENSE-SaltUI) [Material Symbols](plugin/resources/META-INF/LICENSE-Material-Symbols) [Compose 索引工具](tools/LICENSE-RestoreComposeIndex)。
- v0.4.0 发布包采用 LGPL v2.1或更高版本许可的 FFmpeg。[已发布源码归档包（v0.4.0）](https://github.com/Jethuit/SPW-AutoMix/releases/download/v0.4.0/SPW-AutoMix-v0.4.0-FFmpeg-source.zip)。
