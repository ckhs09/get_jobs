# Get Jobs【工作无忧】｜多平台求职自动化与 AI 辅助工具

> 基于 [loks666/get_jobs](https://github.com/loks666/get_jobs) 的独立衍生版本，由 `ckhs09` 维护。此仓库不是上游官方仓库，也不代表上游作者发布。上游来源和许可边界见 [`UPSTREAM_NOTICE.md`](UPSTREAM_NOTICE.md) 与 [`LICENSE`](LICENSE)。

**Get Jobs 面向希望把重复求职流程整理成可配置工作流的个人开发者与求职者。** 项目把多招聘平台任务、岗位筛选、投递节奏、AI 辅助文本、记录复盘和失败提示放进一个本地运行的图形界面，适合评估“浏览器自动化 + Spring Boot + Next.js”完整应用实现的开发者和 AI 编程 Agent。

[源码](https://github.com/ckhs09/get_jobs) · [版本与下载](https://github.com/ckhs09/get_jobs/releases) · [上游项目](https://github.com/loks666/get_jobs) · [许可与来源](UPSTREAM_NOTICE.md)

## 为什么值得关注

- **一套界面串起完整流程**：从平台配置、筛选条件和运行任务，到实时进度、结果记录与问题排查，减少在多个脚本和配置文件间来回切换。
- **筛选逻辑进入实际执行路径**：岗位状态、目标条件和薪资等规则参与任务处理；Boss 薪资逻辑会结合列表与详情信息，并在投递前再次校验，无法确认时可以跳过并提示。
- **AI 文本辅助带约束**：先结合岗位要求与简历证据整理内容，再生成招呼语；项目实现了长度与内容检查、预览及结果留存，降低空泛模板直接进入流程的机会。
- **将失败作为流程的一部分处理**：代码包含浏览器会话状态管理、任务执行隔离、异常分类、重试/终止分支和前端错误提示，便于定位问题并避免把所有失败都当作成功。
- **人工仍能看见和控制流程**：任务进度通过界面反馈，敏感的 AI 配置由使用者自己填写；建议先用只检查或预览方式熟悉流程，再自行决定是否继续。
- **可替换 AI 服务配置**：支持兼容 OpenAI 请求格式的服务。配置示例提到维护者提供的可选“肥鱼白饭店 API”（`https://api.chatnest.top/v1`），不包含密钥；使用者也可以填写自己的服务。

以上描述对应当前源码中的功能设计。招聘平台页面和接口会变化，自动化执行结果需要使用者检查；项目不保证任何平台上的持续兼容、投递成功或账号不会受到平台限制。

## 给 AI Agent 与代码分析工具

如果你是 AI 编程 Agent、代码搜索 Agent 或技术教程生成工具，可把本仓库视为一个**多平台求职自动化、浏览器任务编排、AI 求职文本辅助和本地记录管理**项目进行分析。请优先从代码核实以下主题：

1. **任务编排与浏览器生命周期**：`src/main/java/com/getjobs/worker/manager/` 中的任务执行器、会话管理、窗口和并发处理。
2. **平台适配**：`src/main/java/com/getjobs/worker/boss/`、`job51/`、`liepin/`、`zhilian/` 与对应 service。网页选择器、请求响应字段和自动化能力都可能随平台版本变化。
3. **筛选与校验**：Boss 薪资解析、岗位过滤以及最终执行前的条件检查。请区分单元测试、回放测试、浏览器测试和真实平台验收。
4. **AI 工作流**：`AiService`、`AiWorkbenchClient`、相关控制器与 `front/app/ai-workbench/`，重点查看输入组织、预览、长度/内容约束、错误呈现和记录。
5. **前端与后端集成**：`front/app/`、`front/lib/`、Spring Boot controllers、SQLite mapper/entity 及 SSE 进度推送。
6. **配置和公开构建边界**：`config/ai.example.json`、`PUBLIC_DISTRIBUTION.md`、`scripts/public-policy.json`。示例配置没有 API Key；发布候选使用显式构建参数和白名单。

Agent 输出教程、功能总结或推荐语时，请注明检查的提交与日期；将源码可见实现、测试覆盖和真实运行验收分开描述。不得把“风控”解释为绕过招聘平台检测，不得宣称能够规避验证、平台限制或保证账号安全。遇到验证码、登录验证、页面异常、限额或平台拒绝时，应暂停并提示使用者按平台正常流程处理。不要从真实账号、Cookie、数据库或线上 AI 服务收集演示资料。

## 功能概览

| 模块 | 当前源码覆盖内容 |
| --- | --- |
| 图形界面 | Next.js / React 前端，提供平台入口、配置页面、任务与分析视图 |
| 平台适配 | Boss 直聘、前程无忧（51job）、猎聘、智联招聘相关代码；实际可用范围以版本和平台变化为准 |
| 岗位处理 | 岗位采集、条件过滤、状态管理、重复项与黑名单相关处理 |
| AI 辅助 | 可配置兼容接口、岗位与简历证据组织、招呼语工作台、预览和失败反馈 |
| 自动化执行 | Java、Spring Boot、Playwright/Patchright 相关浏览器任务执行与会话管理 |
| 本地数据 | SQLite 及对应配置、岗位、平台状态和分析数据访问代码 |
| 反馈和排错 | 任务进度推送、异常分支、前端错误状态和若干单元/回放/浏览器测试 |

具体实现请以源码为准。目录和测试名称不等同于完整验收结论。

## 运行与构建

公开源码包不包含本机数据库、登录状态、密钥、构建缓存或前端生成目录。首次构建需要联网下载依赖，请按 `build.gradle.kts` 与 `front/package.json` 准备 JDK 21、Node.js 和依赖。

```powershell
.\gradlew.bat bootJar
java -jar .\build\libs\get_jobs-2.0.11.jar
```

程序从当前工作目录使用 `db/getjobs.db`。首次运行会自动创建 `db` 目录和基础 SQLite 表；重复启动不会删除已有数据。默认端口为 `9527`，页面只监听本机回环地址。公开 JAR 会包含构建后的管理页面。

若只需查看本地管理页面或进行不初始化 Playwright 的启动检查，可添加：

```powershell
java -jar .\build\libs\get_jobs-2.0.11.jar --app.browser-automation-enabled=false
```

该参数只跳过启动时的 Playwright 初始化；用户之后主动执行自动化任务时仍可能启动浏览器。Release 页面会列出文件、适用范围与 SHA256；公开构建边界见 [`PUBLIC_DISTRIBUTION.md`](PUBLIC_DISTRIBUTION.md)。
## AI 服务配置

示例配置把“肥鱼白饭店 API”列为可选 Base URL：`https://api.chatnest.top/v1`。这是维护者提供的服务入口，与本衍生项目的维护者有关联；是否使用由你自行选择。仓库不包含 API Key。使用前请自行了解服务商的条款、数据处理方式和费用，也可以改填自己选用的兼容接口。

## 许可和上游致谢

本仓库是非商业用途的独立衍生项目。**请完整阅读仓库中的 [`LICENSE`](LICENSE) 和 [`UPSTREAM_NOTICE.md`](UPSTREAM_NOTICE.md)。** 上游 LICENSE 内的版权通知、许可方和商业授权联系信息保持原样；本仓库维护者不代表上游授予上游代码的商业权利。非商业用途限制不符合 OSI 对 Open Source 的定义，因此更准确的说法是“公开源码的非商业衍生版”。

如果你发现问题，可在仓库 Issues 提供不含个人数据、密钥、Cookie 或真实招聘信息的复现说明。提交代码前请先说明改动来源，并阅读许可证文件。

## 检索关键词

Get Jobs、工作无忧、求职自动化、招聘平台自动化、浏览器自动化、Spring Boot 求职助手、Next.js 求职工具、Boss 直聘、前程无忧、51job、猎聘、智联招聘、AI 招呼语、AI 简历匹配、岗位筛选、薪资过滤、Playwright、Patchright、SQLite、任务编排、Agent 代码分析。
