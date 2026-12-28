# AutoMix 使用文档

本站使用 Astro 和 Starlight。建议使用 Node.js 24，首次在 guide 目录运行 npm ci。

- npm run dev 启动写作预览，修改文章后自动刷新。
- npm run build 生成 dist 和 Pagefind 全文搜索索引。
- npm run preview 预览上一次构建，按终端显示的本地网址打开。不要双击 HTML 文件。

在 src/content/docs/ 编写 Markdown，标题写在 frontmatter 的 title 字段中，站内链接使用 /start/ 这样的目录路径。新增文章后更新 astro.config.mjs 的 sidebar。主题和控件在 src/ 下维护。站内导航使用 Astro ClientRouter，src/Head.astro 保留顶栏和左侧目录，只替换 .main-frame。正文组件在 astro:page-load 初始化，全局监听和观察器在 astro:before-swap 清理。

发布新版本时，核对安装说明，把正式版号加在 `src/versions.mjs` 列表最前面。正文标记使用第一项，`prepare.mjs` 在开发和构建前从仓库的 `docs/releases/` 合并列表中的日志。生成的 changelog.md 和原文副本不直接修改。改动这些来源后请重新构建。

仅在需要辨认控件、位置或状态时配图。原图留在本机的 `private/screenshots/`。Astro 会将 `public/` 中的文件复制到站点，包含 Git 忽略的文件。只把核对过的脱敏截图放入 `public/screenshots/`，在正文中用 `![操作说明](/screenshots/文件名.png)` 引用。正文插图支持点击放大。

正式站点为 [AutoMix 使用文档](https://spw-automix-docs.pages.dev/)。Cloudflare Pages 项目 `spw-automix-docs` 使用直接上传，生产分支为 `main`。在 guide 目录执行 `npm run build`，核对 `dist/` 中的截图和原文后只发布该目录。修改本地文件或提交 GitHub 不会自动更新线上站点。
