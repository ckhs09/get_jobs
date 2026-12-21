import java.time.LocalDate
import org.springframework.boot.gradle.tasks.run.BootRun

plugins {
    java
    id("org.springframework.boot") version "3.5.16"
    // 使用 BOM(platform) 管理版本，不需要 dependency-management 插件
    // id("io.spring.dependency-management") version "1.1.6"
}

group = "com.getjobs"
version = "2.0.11"

java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }
}

repositories {
    maven { url = uri("https://maven.aliyun.com/repository/public") }
    mavenCentral()
}

dependencies {
    // 用 Spring Boot 官方 BOM 管理版本（推荐）
    implementation(platform("org.springframework.boot:spring-boot-dependencies:3.5.16"))

    // 受 BOM 管理的依赖（不写版本）
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    implementation("org.apache.httpcomponents.client5:httpclient5-fluent")

    // 不在 BOM 中的依赖（写版本）
    // 1.62.0 是为了和 patchright-core 1.62.1 对齐（见 installPatchrightDriver 任务）。
    // 不要降到 1.51：patchright-core 1.51.3 的 locator.count() 是坏的（_progress is not defined）
    implementation("com.microsoft.playwright:playwright:1.62.0")
    implementation("com.baomidou:mybatis-plus-spring-boot3-starter:3.5.9")
    implementation("org.xerial:sqlite-jdbc:3.45.1.0")
    // 代码生成器（MyBatis-Plus Generator + Freemarker 模板）
    implementation("com.baomidou:mybatis-plus-generator:3.5.9")
    implementation("org.freemarker:freemarker:2.3.32")
    implementation("org.json:json:20231013")
    implementation("io.github.cdimascio:dotenv-java:2.2.0")
    implementation("jakarta.annotation:jakarta.annotation-api:2.1.1")
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    // Lombok：两行不是重复声明，两个配置各管一段，缺一不可
    //   compileOnly         -> 只在编译期可见，不进运行时 classpath、不打进 jar
    //   annotationProcessor -> 注解处理器，@Data/@Slf4j 这些代码是它生成的
    // 少了 compileOnly，src/main 里的 import lombok.* 会全部编译失败；
    // 少了 annotationProcessor，编译能过但生成的方法不存在，留到运行时才炸。
    // 版本号提成变量，避免两行各写一遍、日后升级漏改。
    val lombok = "org.projectlombok:lombok:1.18.42"
    compileOnly(lombok)
    annotationProcessor(lombok)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform { excludeTags("browser") }
    val unitTestTempDir = layout.buildDirectory.dir("tmp/unit-test").get().asFile
    doFirst { unitTestTempDir.mkdirs() }
    systemProperty("java.io.tmpdir", unitTestTempDir.absolutePath)
    environment("TMP", unitTestTempDir.absolutePath)
    environment("TEMP", unitTestTempDir.absolutePath)
}

// 显示已过时 API 的详细告警，便于定位并修复
tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:deprecation"))
}

// 让 bootJar 里带上 build-info（可在 Actuator /info 里看到）
springBoot {
    buildInfo()
}

// ---------------------------------------------------------------------------
// Patchright driver
//
// playwright-java 本身只是个壳，真正干活的是它拉起的 Node driver 进程。
// Patchright 是打过反检测补丁的 Playwright（去掉 Runtime.enable / Console.enable 泄漏、
// 加 --disable-blink-features=AutomationControlled 等），官方只出 Python/Node/.NET，
// 没有 Java 版；但 Java 客户端支持 -Dplaywright.cli.dir 指向一个预装的 driver 目录，
// 所以可以让 Java 客户端去驱动 patchright 的 Node driver。
//
// 目录结构要求（见 com.microsoft.playwright.impl.driver.Driver）：
//     <driverDir>/package/cli.js   <- patchright-core 包内容
// node 可执行文件用本机的，通过 PLAYWRIGHT_NODEJS_PATH 传进去。
// ---------------------------------------------------------------------------
val patchrightVersion = "1.62.1"
val patchrightDriverDir = layout.buildDirectory.dir("patchright-driver")

val installPatchrightDriver = tasks.register("installPatchrightDriver") {
    group = "playwright"
    description = "下载 patchright-core 并装配成 playwright-java 能识别的 driver 目录"

    val outDir = patchrightDriverDir
    outputs.dir(outDir)

    doLast {
        val driverDir = outDir.get().asFile
        val packageDir = File(driverDir, "package")
        val marker = File(driverDir, ".version")

        if (marker.isFile && marker.readText().trim() == patchrightVersion && File(packageDir, "cli.js").isFile) {
            logger.lifecycle("patchright-core $patchrightVersion 已就绪: $packageDir")
            return@doLast
        }

        driverDir.deleteRecursively()
        driverDir.mkdirs()

        logger.lifecycle("正在下载 patchright-core@$patchrightVersion ...")
        val npm = if (System.getProperty("os.name").lowercase().contains("windows")) "npm.cmd" else "npm"
        providers.exec {
            commandLine(npm, "install", "patchright-core@$patchrightVersion",
                    "--prefix", driverDir.absolutePath, "--no-audit", "--no-fund", "--loglevel=error")
        }.result.get().assertNormalExitValue()

        val installed = File(driverDir, "node_modules/patchright-core")
        if (!File(installed, "cli.js").isFile) {
            throw GradleException("patchright-core 安装后没找到 cli.js: $installed")
        }
        // Driver 期望的是 <driverDir>/package/cli.js，把包整个搬过去
        copy {
            from(installed)
            into(packageDir)
        }
        marker.writeText(patchrightVersion)
        logger.lifecycle("patchright driver 已装配: $packageDir")
    }
}

val isWindowsOs = System.getProperty("os.name").lowercase().contains("windows")

/** 在 PATH 里找可执行文件，Windows 上要连 .cmd / .exe 一起找 */
fun findOnPath(name: String): File? {
    val candidates = if (isWindowsOs) listOf("$name.cmd", "$name.exe", "$name.bat", name) else listOf(name)
    val dirs = System.getenv("PATH")?.split(File.pathSeparator).orEmpty()
    for (dir in dirs) {
        if (dir.isBlank()) continue
        for (candidate in candidates) {
            val file = File(dir.trim(), candidate)
            if (file.isFile) return file
        }
    }
    return null
}

/** 本机 node 可执行文件路径，交给 Driver 用（PLAYWRIGHT_NODEJS_PATH） */
fun resolveNodePath(): String? = findOnPath("node")?.absolutePath

// ---------------------------------------------------------------------------
// 前端（管理页面）构建
//
// 管理页面是 front/ 这个 Next.js 工程静态导出的产物，落在 src/main/resources/dist。
// 那个目录在 .gitignore 里，clone 下来没有；不构建的话启动日志会打
// "未找到可用的管理页面，跳过自动打开浏览器"，浏览器也不会弹出来。
//
// 注意不能用 `pnpm run build:prod`：pnpm 跑脚本前会做依赖检查，而本项目的
// sharp / unrs-resolver 构建脚本被 pnpm 默认忽略，检查会以退出码 1 结束，
// 把真正的构建挡在外面。所以这里直接用 node 调 next 和复制脚本。
// ---------------------------------------------------------------------------
val frontendDir = layout.projectDirectory.dir("front").asFile
val frontendDistDir = layout.projectDirectory.dir("src/main/resources/dist").asFile

val buildFrontend = tasks.register("buildFrontend") {
    group = "frontend"
    description = "构建 Next.js 管理页面并复制到 src/main/resources/dist（源码变化时重建，-PrebuildFrontend 强制重建）"

    val forceRebuild = providers.gradleProperty("rebuildFrontend").isPresent

    inputs.files(fileTree(frontendDir) {
        exclude("node_modules/**", ".next/**", "out/**", "dist/**", ".git/**",
                "next-env.d.ts", "**/*.tsbuildinfo")
    })
    outputs.dir(frontendDistDir)
    outputs.upToDateWhen { !forceRebuild }

    onlyIf {
        when {
            !frontendDir.isDirectory -> {
                logger.lifecycle("没有 front 目录，跳过前端构建")
                false
            }
            else -> true
        }
    }

    doLast {
        val node = findOnPath("node")
        if (node == null) {
            logger.warn("PATH 里没找到 node，跳过前端构建；管理页面将不可用。" +
                    "装好 Node.js 后执行: gradlew buildFrontend -PrebuildFrontend")
            return@doLast
        }

        // 依赖没装（或只剩个空目录）时先补上
        if (!File(frontendDir, "node_modules/next").isDirectory) {
            val corepack = findOnPath("corepack")
            if (corepack == null) {
                logger.warn("前端依赖未安装，且 PATH 里没有 corepack，跳过前端构建。" +
                        "可手动执行: cd front && pnpm install")
                return@doLast
            }
            logger.lifecycle("安装前端依赖（corepack pnpm install）...")
            // pnpm 会因为"忽略了 sharp/unrs-resolver 的构建脚本"以 1 退出，
            // 这不是真失败，所以不校验退出码，改为下面检查 node_modules 是否到位
            providers.exec {
                workingDir = frontendDir
                commandLine(corepack.absolutePath, "pnpm", "install")
                isIgnoreExitValue = true
            }.result.get()

            if (!File(frontendDir, "node_modules/next").isDirectory) {
                logger.warn("前端依赖安装后仍找不到 next，跳过前端构建")
                return@doLast
            }
        }

        logger.lifecycle("构建管理页面（next build）...")
        providers.exec {
            workingDir = frontendDir
            commandLine(node.absolutePath, "node_modules/next/dist/bin/next", "build")
        }.result.get().assertNormalExitValue()

        logger.lifecycle("复制构建产物到 src/main/resources/dist ...")
        providers.exec {
            workingDir = frontendDir
            commandLine(node.absolutePath, "scripts/copy-dist.mjs")
        }.result.get().assertNormalExitValue()

        logger.lifecycle("管理页面已就绪: $frontendDistDir")
    }
}

// 打包时也要把管理页面带进 jar：dist 在 src/main/resources 下，由 processResources 收集
tasks.named("processResources") {
    dependsOn(buildFrontend)
}

// Opt-in public candidate packaging: never collect arbitrary local resource files.
// This does not change database configuration, normal builds or runtime behavior.
if (providers.gradleProperty("publicDistribution").isPresent) {
    sourceSets.named("main") {
        resources.setIncludes(setOf("application.yaml", "banner.txt", "dist/**", "META-INF/build-info.properties"))
    }
}


// 正确地配置 BootRun（注意类型是 BootRun）
tasks.named<BootRun>("bootRun") {
    dependsOn(installPatchrightDriver, buildFrontend)

    systemProperty("file.encoding", "UTF-8")
    // Java 18+：强制 stdout/stderr 用 UTF-8，避免 Windows 控制台中文乱码
    systemProperty("stdout.encoding", "UTF-8")
    systemProperty("stderr.encoding", "UTF-8")
    systemProperty("sun.stdout.encoding", "UTF-8")
    systemProperty("sun.stderr.encoding", "UTF-8")
    // 示例：把当天日期传给日志或应用
    systemProperty("LOG_DATE", LocalDate.now().toString())
    // 可选：对齐端口
    // systemProperty("server.port", "8888")

    // 让 playwright-java 用 patchright 的 driver，而不是自带的 driver-bundle
    systemProperty("playwright.cli.dir", patchrightDriverDir.get().asFile.absolutePath)
    resolveNodePath()?.let { environment("PLAYWRIGHT_NODEJS_PATH", it) }
}

// 可选浏览器回归测试：使用临时档案和无窗口 Chrome，仅访问本地测试内容。
tasks.register<Test>("browserTest") {
    group = "verification"
    description = "验证后台标签页操作（临时档案、无窗口 Chrome，不访问招聘网站）"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("browser") }
    dependsOn(tasks.testClasses, installPatchrightDriver)
    systemProperty("playwright.cli.dir", patchrightDriverDir.get().asFile.absolutePath)
    // JUnit @TempDir 默认写到用户级 %TEMP%；固定到项目构建目录后，
    // 沙箱环境和受限 Windows 账户都能稳定创建浏览器临时档案。
    val browserTestTempDir = layout.buildDirectory.dir("tmp/browser-test").get().asFile
    doFirst { browserTestTempDir.mkdirs() }
    systemProperty("java.io.tmpdir", browserTestTempDir.absolutePath)
    // Playwright 的 Node 驱动不读取 java.io.tmpdir，而使用进程环境里的 TMP/TEMP。
    environment("TMP", browserTestTempDir.absolutePath)
    environment("TEMP", browserTestTempDir.absolutePath)
    resolveNodePath()?.let { environment("PLAYWRIGHT_NODEJS_PATH", it) }
}
