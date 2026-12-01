import { defineConfig } from 'vitepress'

export default defineConfig({
  lang: 'zh-CN',
  title: 'OfferPilot 职航 - 求职自动化控制台',
  description: '本地运行的多平台求职自动化工具，支持 Boss直聘、猎聘、智联招聘的岗位搜索、智能过滤与批量投递。',
  
  // GitHub Pages 使用仓库路径，本地开发使用根路径。
  base: process.env.DOCS_BASE || (process.env.GITHUB_ACTIONS ? '/offerpilot/' : '/'),
  lastUpdated: true,

  vite: {
    server: {
      watch: {
        ignored: ['**/dist/**', '**/.vitepress/dist/**']
      }
    }
  },

  head: [
    ['link', { rel: 'icon', type: 'image/svg+xml', href: '/icon.svg' }],
    ['meta', { name: 'keywords', content: 'OfferPilot, 职航, 找工作, 自动投简历, Boss直聘, 猎聘, 智联招聘, 求职自动化, 开源求职助手' }],
    ['meta', { name: 'author', content: 'OfferPilot' }]
  ],

  themeConfig: {
    logo: '/icon.svg',
    siteTitle: 'OfferPilot 职航',

    // 内置本地离线全文搜索（支持中文分词与提示词）
    search: {
      provider: 'local',
      options: {
        locales: {
          root: {
            translations: {
              button: {
                buttonText: '搜索文档',
                buttonAriaLabel: '搜索文档'
              },
              modal: {
                noResultsText: '无法找到相关结果',
                resetButtonTitle: '清除查询条件',
                footer: {
                  selectText: '选择',
                  navigateText: '切换',
                  closeText: '关闭'
                }
              }
            }
          }
        }
      }
    },

    // 顶部导航栏
    nav: [
      { text: '首页', link: '/' },
      { text: '项目介绍', link: '/guide/introduction' },
      { text: '🚀 快速开始', link: '/guide/quick-start' },
      { text: '⚙️ 核心配置', link: '/guide/config' },
      { text: '❓ 常见问题', link: '/guide/faq' },
      {
        text: '相关资源',
        items: [
          { text: 'GitHub 仓库', link: 'https://github.com/YOUR_GITHUB_USER/offerpilot' },
          { text: '界面截图', link: '/guide/screenshots' },
          { text: '社区与贡献', link: '/guide/community' },
          { text: '更新日志', link: '/guide/changelog' }
        ]
      }
    ],

    // 侧边栏结构化配置
    sidebar: [
      {
        text: '📖 指南与入门',
        items: [
          { text: '项目介绍与背景', link: '/guide/introduction' },
          { text: '5分钟快速上手', link: '/guide/quick-start' }
        ]
      },
      {
        text: '⚙️ 系统配置详解',
        items: [
          { text: '核心与各平台配置', link: '/guide/config' }
        ]
      },
      {
        text: '🛡️ 进阶与运维',
        items: [
          { text: '常见问题与排错指南', link: '/guide/faq' },
          { text: '更新日志与版本历史', link: '/guide/changelog' },
          { text: '界面与运行截图', link: '/guide/screenshots' },
          { text: '社区、贡献与支持', link: '/guide/community' },
        ]
      }
    ],

    // 编辑与更新配置
    editLink: {
      pattern: 'https://github.com/YOUR_GITHUB_USER/offerpilot/edit/main/docs/:path',
      text: '在 GitHub 上编辑此页'
    },
    lastUpdated: {
      text: '最后更新于',
      formatOptions: {
        dateStyle: 'short',
        timeStyle: 'medium'
      }
    },

    // 社交链接
    socialLinks: [
      { icon: 'github', link: 'https://github.com/YOUR_GITHUB_USER/offerpilot' }
    ],

    // 页脚配置
    footer: {
      message: 'Released under the PolyForm Noncommercial 1.0.0 License.',
      copyright: 'Copyright © OfferPilot 职航'
    },

    docFooter: {
      prev: '上一篇',
      next: '下一篇'
    },
    outline: {
      label: '页面导航',
      level: [2, 3]
    }
  }
})
