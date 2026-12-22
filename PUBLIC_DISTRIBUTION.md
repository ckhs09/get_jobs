# 公开候选包边界（第一批：配置隔离）

本轮仅配置隔离，不是正式发布验收。不要直接压缩工作目录、克隆目录或 `.git`；本地历史仍有未清理的旧敏感对象，本轮不改写历史。

## 什么可以进入候选包

唯一入口为 `scripts/public-policy.json` 中列出的精确文件和受类型限制的源码目录。执行：

```powershell
python scripts/public_package.py --source-only
# 在完成下述公开构建后，加上二进制检查：
python scripts/public_package.py
```

输出只允许放在本开发副本的 `public-output` 下；目录存在时拒绝覆盖。候选输出含源码 ZIP、（如已构建）一个明确的二进制文件、SHA256 清单和检查结果。不是压缩整个目录，不带 `.git`，也不允许自行改用 `git archive HEAD` 作为已审发布物。

## 禁止发布

- 真实 `local.properties`、`.env*`、个人 AI 服务配置、API Key/Webhook。
- 数据库及 WAL/SHM/journal、Cookie、浏览器登录档案、简历和聊天/页面截图/XML、日志。
- keystore、密码、签名私钥、私有备份、Git bundle/历史、编译缓存。
- 根目录旧 APK/JAR、本机启动入口、诊断文档、机器缓存。
- 未审阅图片、二维码、个人捐赠/联系图片和扩展安装包。

已有合成测试 XML 和 Java 简历导入代码不属于个人简历；只有白名单路径可进入。源码允许路径也会扫描，不是单靠 `.gitignore`。以后新增文件不会当然可发布，应先审查再修改白名单。

`config/ai.example.json` 只是字段说明，不是自动导入器。主 Base URL 默认 `https://api.chatnest.top/v1`（肥鱼白饭店 API，作者运营、非必选）；备用示例用 `.invalid`。主、备用 Key 和模型均为空，用户自行选择，不默选未核实模型。

## 检查边界

工具扫描解包内容、敏感路径/凭据特征、SQLite 文件头；用 `--sentinels` 可提供仅含虚构值的 JSON 数组做负面检查，错误不输出配置值。JAR 依赖也递归检查虚构标记。输出包含 SHA256，但不是完整隐私审计，也不代表许可证/历史/兼容性已经通过。不能把真实密钥传给 `--sentinels`，更不能把检查报告当成公开 Git 历史许可。

本次仅允许在隔离目录启动本地 JAR 检查首页与配置 API；不登录、不投递、不调用 AI 服务、不接触真实平台账号。

## 网页公开构建资源边界

普通自用构建行为不变。公开候选必须显式传 `-PpublicDistribution`：应用资源仅收集 `application.yaml`、`banner.txt`、生成的 `dist/**`（以及 Gradle 生成的 build-info），不收集原目录其他图片、个人简历、扩展或 settings.xml。Java 类和第三方依赖仍正常打包。没有修改图片发送代码；公开包不携带任何人的图片简历。

```powershell
.\gradlew.bat bootJar -PpublicDistribution --no-daemon
python scripts/public_package.py
```

源码 ZIP 不包含前端生成的 dist，接收者需按已有构建方法构建。若只用后端构建验证 JAR（跳过前端），只能称作后端检查产物，不是完整网页候选。启动时会创建 `db` 目录和 `CREATE TABLE IF NOT EXISTS` 基础表，不覆盖已有表数据。管理页面可从 JAR classpath 加载。`app.browser-automation-enabled=false` 可跳过启动时 Playwright 初始化。只有在全新工作目录完成隔离启动、页面和配置 API 检查后，才可标注这些检查结果；这不代表平台业务验收。

网页 AI 配置仍在用户本地配置存储，不自动导入示例、不拷贝作者数据库。空目录建库与管理页启动方式已调整；AI 调用逻辑未在本次验收中触发。
