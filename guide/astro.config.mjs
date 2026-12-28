import { defineConfig } from 'astro/config'
import starlight from '@astrojs/starlight'

export default defineConfig({
  site: 'https://spw-automix-docs.pages.dev',
  prefetch: { prefetchAll: true, defaultStrategy: 'hover' },
  integrations: [starlight({
    title: 'AutoMix',
    favicon: '/automix.svg',
    defaultLocale: 'root',
    locales: { root: { label: '简体中文', lang: 'zh-CN' } },
    customCss: ['./src/site.css'],
    // 等待三栏内容完成解析，避免切页时先绘制只有顶栏的一帧。
    head: [{
      tag: 'link',
      attrs: { rel: 'expect', href: '#docs-frame-ready', blocking: 'render' },
    }],
    components: {
      Head: './src/Head.astro',
      MobileTableOfContents: './src/MobileContents.astro',
      PageFrame: './src/PageFrame.astro',
      ThemeSelect: './src/ThemeSelect.astro',
      Header: './src/Header.astro',
      SiteTitle: './src/SiteTitle.astro',
      PageTitle: './src/PageTitle.astro',
      TableOfContents: './src/Contents.astro',
      Sidebar: './src/Sidebar.astro',
    },
    social: [{ icon: 'github', label: 'GitHub', href: 'https://github.com/Jethuit/SPW-AutoMix' }],
    tableOfContents: { minHeadingLevel: 2, maxHeadingLevel: 2 },
    sidebar: [
      { label: '介绍', link: '/' },
      { label: '快速开始', items: ['install', 'overview', 'start'] },
      { label: '过渡算法', collapsed: true, items: ['algorithms', 'local'] },
      { label: '双轨编辑器', collapsed: true, items: ['songs', 'waveform', 'presets', 'audition', 'save'] },
      { label: 'AI 过渡', collapsed: true, items: ['gemini', 'auto-transition', 'candidates'] },
      { label: '向量曲库', collapsed: true, items: ['library', 'automatic', 'progress'] },
      { label: '歌曲匹配', collapsed: true, items: ['match', 'queue', 'replace'] },
      { label: '配置', collapsed: true, items: ['settings', 'keys', 'usage', 'data'] },
      { label: '参考', collapsed: true, items: ['privacy', 'faq', 'changelog'] },
    ],
  })],
})
