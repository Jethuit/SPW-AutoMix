import { defineConfig } from 'astro/config'
import starlight from '@astrojs/starlight'

export default defineConfig({
  prefetch: { prefetchAll: true, defaultStrategy: 'hover' },
  integrations: [starlight({
    title: 'AutoMix',
    favicon: '/logo.svg',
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
      { label: '概览', link: '/' },
      { label: '快速开始', items: ['install', 'start'] },
      { label: '双轨编辑器', collapsed: true, items: ['songs', 'waveform', 'save'] },
      { label: '向量曲库', collapsed: true, items: ['library', 'automatic'] },
      { label: '匹配下一首', collapsed: true, items: ['match', 'queue'] },
      { label: 'Gemini', collapsed: true, items: ['keys', 'gemini', 'usage'] },
      'data', 'faq', 'changelog',
    ],
  })],
})
