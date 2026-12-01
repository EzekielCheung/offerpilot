---
layout: home

hero:
  name: "OfferPilot 职航"
  text: "把重复投递交给程序"
  tagline: "多平台求职自动化控制台<br>岗位智能过滤 · 企业黑名单 · 批量投递"
  actions:
    - theme: brand
      text: 🚀 5 分钟快速上手
      link: /guide/quick-start
    - theme: alt
      text: ⭐ GitHub
      link: https://github.com/YOUR_GITHUB_USER/offerpilot

features:
  - icon: 🌐
    title: 三个平台并行
    details: 支持 Boss直聘、猎聘、智联招聘，各自独立的搜索条件与投递策略。
  - icon: 🛡️
    title: 黑名单与精准过滤
    details: 跳过不活跃 HR、猎头岗位与外包公司，沟通不顺的企业自动沉淀进黑名单，不再重复打扰。
  - icon: 🔍
    title: 多轮自动续跑
    details: 命中上限或无新岗位时自动收尾，也支持手动停止，运行进度实时回传到控制台。
  - icon: 💾
    title: 数据全在本机
    details: 配置、投递记录与登录态都存在本地 SQLite，不上传云端。
  - icon: ⚡
    title: 开箱即用
    details: 网页端图形化配置，改完即生效，无需手工编辑配置文件。
  - icon: 🔄
    title: 持久登录
    details: 登录 Cookie 长期保存，大部分平台每周扫码一次即可。
---

## 🖥️ 看得见的求职工作台

从参数配置到运行日志，全部在网页端完成。

![OfferPilot 运行日志](/images/运行日志.png)

[浏览全部界面截图 →](/guide/screenshots) · [了解完整功能 →](/guide/introduction)

::: warning 使用前先了解
目前支持 **Boss直聘、猎聘、智联招聘** 三个平台，前程无忧与拉勾已不再支持。Boss 建议仍以手动投递为主，本工具用于 PC 端辅助。非商业使用免费。
:::

## ⚡ 三步极简启动

```bash
# 1. 克隆项目仓库
git clone https://github.com/YOUR_GITHUB_USER/offerpilot.git
cd offerpilot

# 2. 放置空数据库文件（从 Release 下载 offerpilot.db.template 重命名为 offerpilot.db）
mkdir -p db
# 将下载的 offerpilot.db 放入 db/ 目录

# 3. 启动项目后端
./gradlew bootRun -PrebuildFrontend
```

::: tip 💡 提示
启动后访问 <http://localhost:9527/boss>，配置好城市与期望薪资即可开始投递。详细步骤见 [快速上手教程](/guide/quick-start)。
:::

---

## 📌 关于这个项目

OfferPilot 职航 是一个本地优先的求职自动化工具。后端用 Spring Boot 驱动真实浏览器完成岗位搜索与投递，前端是独立的管理控制台。所有数据留在这台机器上，你随时可以停下、查看、清理。

<div style="text-align: center; margin-top: 2rem; color: var(--vp-c-text-2);">
  <em>把时间留给你真正想聊的岗位。</em>
</div>
