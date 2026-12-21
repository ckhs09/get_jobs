# Get Jobs【工作无忧】— 独立衍生版

这是基于 [loks666/get_jobs](https://github.com/loks666/get_jobs) 制作的独立衍生版本。此仓库由 `ckhs09` 维护，与上游原作者及其官方仓库不是同一个项目，也不代表上游官方发布。

- **源码：** https://github.com/ckhs09/get_jobs
- **下载：** [GitHub Releases](https://github.com/ckhs09/get_jobs/releases)
- **上游来源：** [loks666/get_jobs](https://github.com/loks666/get_jobs)
- **许可说明：** 请阅读仓库中的 [`LICENSE`](LICENSE) 和 [`UPSTREAM_NOTICE.md`](UPSTREAM_NOTICE.md)。上游许可及版权通知保持原样；本仓库不提供商业授权。这个项目不是 OSI 定义的开放源代码软件，因为它限制商业用途。

## 可选 AI 接口

项目配置示例提供一个可选的 OpenAI 兼容接口：**肥鱼白饭店 API**，地址为 `https://api.chatnest.top/v1`。这是维护者提供的服务入口，使用者可以自行决定是否使用，也可以填写自己选择的兼容接口。仓库不包含 API Key；请在本机配置自己的密钥，并自行确认服务条款、隐私政策及可能产生的费用。

## 项目功能

- 图形化界面及求职任务管理
- Boss 直聘、前程无忧、猎聘、智联招聘相关功能
- 岗位过滤、投递状态管理和 AI 辅助文本
- 本地配置与 SQLite 数据存储

具体功能以当前代码和 Release 说明为准。自动化操作可能受招聘平台页面、接口或账号规则变化影响，使用前请自行检查结果。

## 获取源码

```bash
git clone https://github.com/ckhs09/get_jobs.git
cd get_jobs
```

## 构建要求

项目使用 Java 和 Spring Boot；图形界面位于 `front/`，使用 Node.js、npm 与 Next.js。首次构建需要联网下载依赖。可先查看 `build.gradle.kts`、`front/package.json` 和 `PUBLIC_DISTRIBUTION.md` 了解项目提供的构建方式。

桌面 Release 文件和 SHA256 校验值会附在 GitHub Releases 页面。请以对应版本的 Release 说明为准。

## 上游致谢

本项目基于 [loks666/get_jobs](https://github.com/loks666/get_jobs) 的源码继续开发。原作者的版权通知与许可文件保留在本仓库。衍生版本中的修改由本仓库维护者完成；上游代码的权利仍按原有许可和适用的版权规则处理。

欢迎提交问题反馈。提交代码前请先阅读 `LICENSE` 与 `UPSTREAM_NOTICE.md`，并在 Pull Request 中说明改动来源。
