# SPW AutoMix 开发与打包约定

## 打包约定

- 从仓库根目录运行 `py -3 tools/build_plugin.py`。安装包包含 `Beat This! small0` 模型和推理 Worker，使用 SPW 的 BASS 与 ONNX Runtime，默认输出到 `build/libs/`。
- 开发构建使用独立的 `dev` 版本号。包内版本号与文件名一致。正式发布时使用未发布过的正式版本号，已有安装包、发布附件和 Git 标签保持原样。

## GitHub 提交约定

- **提交与推送到 GitHub 统一使用 GitHub CLI（`gh`）**：
  1. 推送前先执行 `gh auth status` 确认已登录目标账号，并执行 `gh auth setup-git` 确保 Git HTTPS 凭证由 `gh` 托管。
  2. 按功能逻辑拆分提交（`git add` + `git commit`），通过 `gh` 认证通道推送分支（`git push origin main`）。
  3. 创建 Release、上传发布附件或管理 PR/Issue 时直接使用 `gh release` / `gh pr` 等命令。
