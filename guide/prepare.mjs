import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { versions } from './src/versions.mjs'

if (existsSync('public/screenshots/keys.png')) {
  throw new Error('请先把密钥管理原图移到 private/screenshots/，避免随文档公开。')
}

const notes = versions.map(version => {
  const source = readFileSync('../docs/releases/v' + version + '.md', 'utf8')
  return source.trim().replace(/^# SPW AutoMix /, '# ').replace(/^#/gm, '##')
})
const docs = 'src/content/docs/'
const intro = '已发布的安装包见 [GitHub 发布记录](https://github.com/Jethuit/SPW-AutoMix/releases)。'
writeFileSync(docs + 'changelog.md', ['---\ntitle: 更新日志\n---', intro, ...notes].join('\n\n'))

mkdirSync('public/raw', { recursive: true })
for (const name of readdirSync(docs)) {
  if (!name.endsWith('.md')) continue
  const source = readFileSync(docs + name, 'utf8')
  writeFileSync('public/raw/' + name, source.replace(/^---\r?\ntitle: (.+)\r?\n---/, '# $1'))
}
copyFileSync('src/sidebar-logo.svg', 'public/automix.svg')

// 保留中文字体的 unicode-range，让浏览器按需加载和跨页复用分片。
const harmony = 'node_modules/harmonyos-sans-sc-webfont-splitted/dist/'
const styles = ['Regular', 'Medium', 'Semibold', 'Bold'].map(name => {
  const css = readFileSync(harmony + name + '.css', 'utf8')
  return css.replace(/src:local.*?url\("\.\//g, 'src:url("../' + harmony)
    .replaceAll('font-display: swap', 'font-display: block')
})
writeFileSync('src/fonts.generated.css', styles.join('\n'))

mkdirSync('public/licenses', { recursive: true })
writeFileSync('public/licenses/HarmonyOS-Sans-SC.txt', [
  'HarmonyOS Sans SC — Copyright 2021-2025 Huawei Device Co., Ltd. All Rights Reserved.',
  'HarmonyOS Sans Fonts License Agreement',
  'https://developer.huawei.com/consumer/cn/doc/design-guides/font-0000001828772001',
  'WOFF2: harmonyos-sans-sc-webfont-splitted 1.1.0',
].join('\n'))
for (const family of ['inter', 'jetbrains-mono']) {
  copyFileSync('node_modules/@fontsource-variable/' + family + '/LICENSE', 'public/licenses/' + family + '.txt')
}
