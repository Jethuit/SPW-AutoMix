# SPW AutoMix 开发与打包约定

## 打包约定

- **本机开发与测试**优先使用轻量安装包。从仓库根目录运行 `py -3 tools/build_plugin.py --system-runtime`。如需测试 AI 节拍，可用 `AUTOMIX_BEAT_DIR` 指向当前开发版的节拍 Worker 和 small0 模型目录。
- **离线测试与正式发布**运行 `py -3 tools/build_plugin.py`，随包提供 `Beat This! small0` 模型和推理 Worker。两种安装包都使用 SPW 的 BASS 与 ONNX Runtime。
- 两种安装包都输出到 `build/libs/`。开发构建使用独立的 `dev` 版本号。包内版本号与文件名一致。正式发布时使用未发布过的正式版本号，已有安装包、发布附件和 Git 标签保持原样。

## GitHub 提交约定

- **提交与推送到 GitHub 统一使用 GitHub CLI（`gh`）**：
  1. 推送前先执行 `gh auth status` 确认已登录目标账号，并执行 `gh auth setup-git` 确保 Git HTTPS 凭证由 `gh` 托管。
  2. 按功能逻辑拆分提交（`git add` + `git commit`），通过 `gh` 认证通道推送分支（`git push origin main`）。
  3. 创建 Release、上传发布附件或管理 PR/Issue 时直接使用 `gh release` / `gh pr` 等命令。
