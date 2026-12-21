package com.getjobs.worker.boss;

import com.getjobs.application.entity.AiEntity;
import com.getjobs.application.service.AiRequestException;
import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BossService;
import com.getjobs.application.service.BossQuotaService;
import com.getjobs.worker.manager.BrowserSessionClosedException;
import com.getjobs.worker.manager.PlaywrightManager;
import com.getjobs.worker.utils.Job;
import com.getjobs.worker.utils.JobUtils;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static com.getjobs.worker.boss.Locators.*;


/**
 * @author loks666
 * 项目链接: <a href=
 * "https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 * Boss直聘自动投递
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class Boss {

    /** 保留旧测试和外部调用方的三参数构造方式；生产环境由 Spring 注入额度服务。 */
    public Boss(BossService bossService, AiService aiService, PlaywrightManager playwrightManager) {
        this(bossService, aiService, playwrightManager, null);
    }

    private Page page;
    @Setter
    private BossConfig config;
    private final BossService bossService;
    private final AiService aiService;
    private final PlaywrightManager playwrightManager;
    private final BossQuotaService bossQuotaService;
    private Set<String> blackCompanies;
    private Set<String> blackRecruiters;
    private Set<String> blackJobs;
    // 记录 encryptId -> encryptUserId 的映射，用于后续更新投递状态
    private final ConcurrentMap<String, String> encryptIdToUserId = new ConcurrentHashMap<>();
    /**
     * 列表接口缓存的 HR 活跃文案（encryptJobId → activeTimeDesc）。
     * 有则点卡前就能跳过死人岗，省掉详情请求和 AI。
     */
    private final ConcurrentMap<String, String> listHrActiveByJobId = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> listSalaryByJobId = new ConcurrentHashMap<>();
    private volatile boolean jobListListenerAttached = false;
    /** AI 明确不可用（额度/认证等）时暂停调用，避免每个岗位重复等待和刷日志。 */
    private volatile long aiUnavailableUntilMs = 0L;
    private volatile String lastAiAuditJson = "{}";
    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private final List<Job> resultList = new ArrayList<>();
    private final ArrayDeque<String> recentGreetingOpenings = new ArrayDeque<>();
    private final ArrayDeque<String> recentEvidenceKeys = new ArrayDeque<>();

    /**
     * 每日成功打招呼上限默认值。平台名义额度更高，但短时间打满很容易触发「限制一天」。
     */
    private static final int DEFAULT_DAILY_GREET_LIMIT = 70;
    private static final int DEFAULT_HOURLY_GREET_LIMIT = 9;
    private static final int DEFAULT_MAX_DETAIL_CLICKS = 50;
    private static final int DEFAULT_BATCH_GREET_SIZE = 8;
    private static final int DEFAULT_BATCH_REST_MIN = 90;
    private static final int DEFAULT_BATCH_REST_MAX = 240;
    private static final long AI_UNAVAILABLE_FALLBACK_MS = 5 * 60_000L;
    private static final long AI_RETRY_EXHAUSTED_PAUSE_MS = 60_000L;
    /** 岗位详情里一旦出现这些明确排除条件，直接跳过，不再调用 AI 或发送招呼。 */
    private static final List<String> DESCRIPTION_EXCLUSION_TERMS = List.of(
            "未毕业请勿投递", "未毕业勿投", "未毕业不要投", "不招未毕业", "不接受未毕业", "暂不招未毕业",
            "在校生勿投", "在校生请勿投递", "不接受在校生", "不招在校生",
            "需已毕业", "要求已毕业", "必须已毕业",
            "请勿海投", "不要海投", "拒绝海投", "不要一键投递", "请勿一键投递"
    );

    /** 今日已成功打招呼数（启动时从库加载，运行中累加） */
    private int successGreetingCount = 0;

    /** 本小时打招呼时间戳，用于小时频控 */
    private final ArrayDeque<Long> greetingTimestamps = new ArrayDeque<>();

    /** 本批评成功打招呼数，满一批后强制长休息 */
    private int greetsSinceBatchRest = 0;

    /** 持续模式下当前账号已检查过的岗位，避免同一账号下一轮重复投递。 */
    private final Set<String> processedJobKeys = ConcurrentHashMap.newKeySet();

    /** 检测到账号受限/操作频繁时置位，整轮投递立刻收工 */
    private boolean riskStopped = false;

    /** 当前关键词和列表地址；账号轮换后在目标上下文恢复同一搜索。 */
    private String activeKeyword;
    private String activeListUrl;
    private String activeCityCode;

    /** Boss 首页，UI 搜索的入口 */
    private static final String BOSS_HOME_URL = "https://www.zhipin.com";
    /**
     * true=先回首页、在搜索框里做一次真实 UI 搜索再进列表页；false=直接拼 URL 跳转。
     * <p>
     * 默认关掉。实测 Boss 首页在受控标签页里会一直转圈加载不完，navigate 要 60 秒才返回，
     * 期间 evaluate / locator 全部无限期阻塞（这两个 API 没有默认超时）—— 启动慢、投递卡死、
     * 管理页面按钮没反应都出在这。而岗位列表页在同一个浏览器里是秒开的。
     * 想重新试 UI 搜索路径时再打开。
     */
    private static final boolean USE_UI_SEARCH = false;
    /** 等待页面加载状态的超时（毫秒），绝不能不设 —— 见 waitForPageSettled 的说明 */
    private static final double LOAD_STATE_TIMEOUT = 10_000;

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    // 通过 Lombok @RequiredArgsConstructor 使用构造器注入 bossService 与 aiService

    public void prepare() {
        // 调整 boss_data 表结构：将 encrypt_id、encrypt_user_id 前置
        try { bossService.ensureBossDataColumnOrder(); } catch (Throwable ignore) {}
        // 从数据库加载黑名单
        this.blackCompanies = bossService.getBlackCompanies();
        this.blackRecruiters = bossService.getBlackRecruiters();
        this.blackJobs = bossService.getBlackJobs();

        log.info("黑名单加载完成: 公司({}) 招聘者({}) 职位({})",
                blackCompanies != null ? blackCompanies.size() : 0,
                blackRecruiters != null ? blackRecruiters.size() : 0,
                blackJobs != null ? blackJobs.size() : 0);
        // 不在页面初始化阶段入库，仅用于后续点击卡片时按需入库

        this.successGreetingCount = bossQuotaService.countToday(playwrightManager.getActiveBossAccountId());
        this.riskStopped = false;
        this.greetsSinceBatchRest = 0;
        log.info("今日已成功打招呼 {}/{}（仅发送成功计入；每小时最多 {} 次）",
                successGreetingCount, dailyGreetLimit(), hourlyGreetLimit());
    }

    /**
     * 执行投递
     */
    public int execute() {
        ensureBrowserSessionOpen("开始投递");
        // 必须在 Playwright 线程里挂监听；prepare() 可能跑在别的线程
        attachJobListResponseListener();
        // 持续投递：只有用户手动停止或平台风控才退出；额度满时在 waitFor... 中切换/等待。
        while (!isStopRequested() && !riskStopped) {
            for (String cityCode : config.getCityCode()) {
                if (isStopRequested()) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return resultList.size();
                }
                if (riskStopped || !waitForHourlySlotIfNeeded()) {
                    return resultList.size();
                }
                postJobByCity(cityCode);
                if (isStopRequested()) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return resultList.size();
                }
                if (riskStopped) {
                    return resultList.size();
                }
            }
            restBeforeNextScan();
        }
        return resultList.size();
    }

    /** 账号轮换后重新绑定页面和列表响应监听器。 */
    public void setPage(Page page) {
        this.page = page;
        this.jobListListenerAttached = false;
        this.listHrActiveByJobId.clear();
        this.listSalaryByJobId.clear();
    }

    /** Whether this run stopped because Boss reported a restriction or verification failure. */
    public boolean isRiskStopped() {
        return riskStopped;
    }

    /**
     * 保证当前账号可用：当前账号额度满则切换到其他可用账号；
     * 所有账号额度都满则等待最早释放的账号，然后自动继续。
     */
    private boolean waitForHourlySlotIfNeeded() {
        while (true) {
            if (isStopRequested()) {
            if (progressCallback != null) {
                progressCallback.accept("用户取消投递", 0, 0);
            }
            return false;
        }
            if (riskStopped) {
                return false;
            }
            if (isAccountQuotaAvailable(playwrightManager.getActiveBossAccountId())) {
                successGreetingCount = bossQuotaService.countToday(playwrightManager.getActiveBossAccountId());
                return true;
            }
            long accountId = playwrightManager.getActiveBossAccountId();
            int dailyUsed = bossQuotaService.countToday(accountId);
            Long nextAt = dailyUsed >= dailyGreetLimit()
                    ? bossQuotaService.nextDailyAvailableAt(accountId, dailyGreetLimit())
                    : bossQuotaService.nextHourlyAvailableAt(accountId, hourlyGreetLimit());
            if (nextAt == null) {
                nextAt = System.currentTimeMillis();
            }
            long waitMs = Math.max(0L, nextAt - System.currentTimeMillis());
            int minutes = Math.max(1, (int) ((waitMs / 60000L) + 1));
            log.info("当前 Boss 账号额度已满，等待约 {} 分钟后自动继续；单账号模式不切换账号", minutes);
            if (progressCallback != null) {
                progressCallback.accept("当前 Boss 账号额度已满，约 " + minutes + " 分钟后自动继续（不切换账号）",
                        successGreetingCount, dailyGreetLimit());
            }
            while (waitMs > 0) {
                if (isStopRequested() || riskStopped) {
                    return false;
                }
                PlaywrightUtil.sleep(Math.min(20, Math.max(1, (int) Math.ceil(waitMs / 1000.0))));
                waitMs = nextAt - System.currentTimeMillis();
            }
        }

    }

    private boolean isAccountQuotaAvailable(long accountId) {
        return bossQuotaService.countToday(accountId) < dailyGreetLimit()
                && bossQuotaService.countLastHour(accountId) < hourlyGreetLimit();
    }

    private void restBeforeNextScan() {
        if (isStopRequested() || riskStopped) {
            return;
        }
        int seconds = ThreadLocalRandom.current().nextInt(120, 181);
        log.info("本轮关键词扫描完成，休息 {} 秒后自动继续扫描新岗位", seconds);
        if (progressCallback != null) {
            progressCallback.accept("本轮扫描完成，" + seconds / 60 + " 分钟后自动扫描新岗位",
                    successGreetingCount, dailyGreetLimit());
        }
        while (seconds > 0 && !isStopRequested() && !riskStopped) {
            int sleepSeconds = Math.min(20, seconds);
            PlaywrightUtil.sleep(sleepSeconds);
            seconds -= sleepSeconds;
        }
    }

    private void sleepUnlessStopped(int seconds) {
        int remaining = seconds;
        while (remaining > 0 && !isStopRequested() && !riskStopped) {
            int sleepSeconds = Math.min(20, remaining);
            PlaywrightUtil.sleep(sleepSeconds);
            remaining -= sleepSeconds;
        }
    }

    /**
     * 关键词间暂停：留在当前岗位列表页随机停留30-90秒，
     * 避免BOSS检测到同一session内连续切换搜索词的自动化行为。
     *
     * <p>不能先导航到BOSS首页。首页在当前受控浏览器里会长时间处于二次导航状态，
     * 导致 locator/evaluate 超时，浏览器看起来卡住且无法点击。岗位列表页本身是稳定的，
     * 下一次关键词直接导航到新的列表URL即可。</p>
     */
    private void pauseBetweenKeywords(String keyword) {
        if (isStopRequested() || riskStopped) {
            return;
        }
        int seconds = ThreadLocalRandom.current().nextInt(30, 91);
        log.info("【{}】关键词处理完成，休息 {} 秒后继续下一关键词（模拟人类浏览行为）", keyword, seconds);
        if (progressCallback != null) {
            progressCallback.accept("关键词[" + keyword + "]完成，" + seconds + "秒后继续下一关键词",
                    successGreetingCount, dailyGreetLimit());
        }

        // 只在当前列表页做少量滚动。滚动失败不能影响关键词间隔和后续投递。
        try {
            for (int i = 0; i < 2 && !isStopRequested() && !riskStopped; i++) {
                try {
                    evaluateBodyWithTimeout(
                            "() => window.scrollBy(0, Math.floor(Math.random() * 180 + 60))",
                            3_000);
                } catch (Exception e) {
                    throwIfBrowserSessionClosed(e, "关键词间模拟浏览");
                    log.warn("关键词间列表滚动失败，保留当前页面并继续等待: {}",
                            e.getMessage());
                    break;
                }
                PlaywrightUtil.sleep(ThreadLocalRandom.current().nextInt(2, 6));
            }
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "关键词间模拟浏览");
            log.warn("关键词间模拟浏览失败，保留当前页面并继续等待: {}",
                    e.getMessage());
        }
        // 扣除就地滚动已消耗的时间，剩余时间继续等待。
        int remaining = Math.max(5, seconds - 12);
        sleepUnlessStopped(remaining);
    }

    /**
     * page.evaluate 没有独立超时，页面主线程失联时会永久阻塞。
     * 限定在 body locator 上执行，确保异常页面最多等待指定时间。
     */
    private void evaluateBodyWithTimeout(String expression, double timeoutMs) {
        page.locator("body").evaluate(expression, null,
                new Locator.EvaluateOptions().setTimeout(timeoutMs));
    }

    private boolean reachedDailySuccessLimit() {
        return bossQuotaService.countToday(playwrightManager.getActiveBossAccountId()) >= dailyGreetLimit();
    }

    private boolean reachedHourlySuccessLimit() {
        return bossQuotaService.countLastHour(playwrightManager.getActiveBossAccountId()) >= hourlyGreetLimit();
    }

    private int dailyGreetLimit() {
        return clampConfig(config == null ? null : config.getDailyGreetLimit(), DEFAULT_DAILY_GREET_LIMIT, 1, 80);
    }

    private int hourlyGreetLimit() {
        return clampConfig(config == null ? null : config.getHourlyGreetLimit(), DEFAULT_HOURLY_GREET_LIMIT, 1, 30);
    }

    private int maxDetailClicks() {
        return clampConfig(config == null ? null : config.getMaxDetailClicks(), DEFAULT_MAX_DETAIL_CLICKS, 10, 150);
    }

    private int batchGreetSize() {
        return clampConfig(config == null ? null : config.getBatchGreetSize(), DEFAULT_BATCH_GREET_SIZE, 3, 30);
    }

    private int batchRestMinSeconds() {
        return clampConfig(config == null ? null : config.getBatchRestMinSeconds(), DEFAULT_BATCH_REST_MIN, 20, 600);
    }

    private int batchRestMaxSeconds() {
        int min = batchRestMinSeconds();
        int max = clampConfig(config == null ? null : config.getBatchRestMaxSeconds(), DEFAULT_BATCH_REST_MAX, 20, 900);
        return Math.max(min, max);
    }

    private static int clampConfig(Integer value, int fallback, int min, int max) {
        int v = value == null ? fallback : value;
        return Math.min(max, Math.max(min, v));
    }

    private void pruneHourlyGreetings() {
        long cutoff = System.currentTimeMillis() - 3_600_000L;
        while (!greetingTimestamps.isEmpty() && greetingTimestamps.peekFirst() < cutoff) {
            greetingTimestamps.pollFirst();
        }
    }

    /**
     * 获取结果列表
     */
    public List<Job> getResultList() {
        return new ArrayList<>(resultList);
    }

    /**
     * 更新黑名单（从聊天记录中）
     */
    public Map<String, Set<String>> updateBlacklistFromChats() {
        page.navigate("https://www.zhipin.com/web/geek/chat");
        PlaywrightUtil.sleep(3);

        int newBlacklistCount = 0;
        boolean shouldBreak = false;
        while (!shouldBreak) {
            try {
                Locator bottomLocator = page.locator(FINISHED_TEXT);
                if (bottomLocator.count() > 0 && "没有更多了".equals(bottomLocator.textContent())) {
                    shouldBreak = true;
                }
            } catch (Exception e) {
                throwIfBrowserSessionClosed(e, "读取聊天列表");
            }

            Locator items = page.locator(CHAT_LIST_ITEM);
            int itemCount = items.count();

            for (int i = 0; i < itemCount; i++) {
                try {
                    Locator companyElements = page.locator(COMPANY_NAME_IN_CHAT);
                    Locator messageElements = page.locator(LAST_MESSAGE);

                    if (i >= companyElements.count() || i >= messageElements.count()) {
                        break;
                    }

                    String companyName = null;
                    String message = null;
                    int retryCount = 0;

                    while (true) {
                        try {
                            companyName = companyElements.nth(i).textContent();
                            message = messageElements.nth(i).textContent();
                            break;
                        } catch (Exception e) {
                            throwIfBrowserSessionClosed(e, "读取聊天列表");
                            retryCount++;
                            if (retryCount >= 2) {
                                log.info("尝试获取元素文本2次失败，放弃本次获取");
                                break;
                            }
                            log.info("页面元素已变更，正在重试第{}次获取元素文本...", retryCount);
                            PlaywrightUtil.sleep(1);
                        }
                    }

                    if (companyName != null && message != null) {
                        boolean match = message.contains("不") || message.contains("感谢") || message.contains("但")
                                || message.contains("遗憾") || message.contains("需要本") || message.contains("对不");
                        boolean nomatch = message.contains("不是") || message.contains("不生");
                        if (match && !nomatch) {
                            if (blackCompanies.stream().anyMatch(companyName::contains)) {
                                continue;
                            }
                            companyName = companyName.replaceAll("\\.{3}", "");
                            if (companyName.matches(".*(\\p{IsHan}{2,}|[a-zA-Z]{4,}).*")) {
                                blackCompanies.add(companyName);
                                // 保存到数据库
                                bossService.addBlacklist("company", companyName);
                                newBlacklistCount++;
                                log.info("黑名单公司：【{}】，信息：【{}】", companyName, message);
                            }
                        }
                    }
                } catch (Exception e) {
                    throwIfBrowserSessionClosed(e, "读取聊天列表");
                    log.error("寻找黑名单公司异常...", e);
                }
            }

            try {
                Locator scrollElement = page.locator(SCROLL_LOAD_MORE);
                if (scrollElement.count() > 0) {
                    scrollElement.scrollIntoViewIfNeeded();
                } else {
                    evaluateBodyWithTimeout("window.scrollTo(0, document.body.scrollHeight);", 5_000);
                }
            } catch (Exception e) {
                throwIfBrowserSessionClosed(e, "滚动聊天列表");
                log.error("滚动元素出错", e);
                break;
            }
        }
        log.info("黑名单公司数量：{}，本次新增：{}", (blackCompanies != null ? blackCompanies.size() : 0), newBlacklistCount);

        Map<String, Set<String>> result = new HashMap<>();
        result.put("blackCompanies", new HashSet<>(blackCompanies != null ? blackCompanies : Collections.emptySet()));
        result.put("blackRecruiters", new HashSet<>(blackRecruiters != null ? blackRecruiters : Collections.emptySet()));
        result.put("blackJobs", new HashSet<>(blackJobs != null ? blackJobs : Collections.emptySet()));
        return result;
    }

    private void postJobByCity(String cityCode) {
        String searchUrl = getSearchUrl(cityCode);
        List<String> keywords = config.getKeywords();
        for (int keywordIndex = 0; keywordIndex < keywords.size(); keywordIndex++) {
            String keyword = keywords.get(keywordIndex);
            ensureBrowserSessionOpen("开始处理关键词");
            // 检查是否需要停止
            if (shouldStopCallback.get()) {
                progressCallback.accept("用户取消投递", 0, 0);
                return;
            }
            if (riskStopped) {
                return;
            }
            if (!waitForHourlySlotIfNeeded()) {
                return;
            }
            if (reachedDailySuccessLimit()) {
                log.info("已达每日成功打招呼上限 {}，停止后续关键词", dailyGreetLimit());
                if (progressCallback != null) {
                    progressCallback.accept(
                            "今日成功打招呼已达上限 " + dailyGreetLimit() + "，停止投递",
                            successGreetingCount, dailyGreetLimit());
                }
                return;
            }

            int postCount = 0;
            int detailClicks = 0;
            // 使用 URLEncoder 对关键词进行编码
            String encodedKeyword = URLEncoder.encode(keyword, StandardCharsets.UTF_8);

            // 每个关键词重新拉列表，清掉上一关键词的活跃缓存
            listHrActiveByJobId.clear();

            String url = searchUrl + (searchUrl.contains("?") ? "&" : "?") + "query=" + encodedKeyword;
            // 单个关键词失败不该让整个投递任务中止，下面整段都包在 try 里
            try {
            // 进列表页 + 等列表渲染，整段带重试
            openJobListWithRetry(keyword, url, cityCode);
            if (riskStopped) {
                return;
            }

            // 1. 基于 footer 出现滚动到底，确保加载全部岗位
            int lastCount = -1;
            int stableTries = 0;
            int staleHits = 0;
            // 上限 300 轮：原来写的是 5000，而且 stableTries 只触发强制触底、从不退出循环，
            // 一旦 footer 选择器匹配不到就会空转几千轮，每轮一次 evaluate + count，
            // 能把 playwright 线程占死几十分钟 —— 整个应用跟着卡住、投递任务也永远结束不了。
            page.setDefaultTimeout(5000);
            boolean loadedAll = false;
            for (int i = 0; i < 300; i++) {
                // 停止检查：滚动加载过程中也要及时响应
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return;
                }
                // 滚动加载期间 Boss 会频繁增删 frame，Playwright 派发这些事件时可能
                // 引用到已销毁的 frame（Object doesn't exist: frame@...），异常会顺着
                // 当时在飞的那个调用抛出来。这类异常和调用本身无关，跳过这一轮继续滚就行。
                try {
                    // footer 可见不能立刻就当作"加载完了"：窗口最大化时首屏很短，
                    // 第一轮 footer 就是可见的，会导致只拿到首屏 15 个岗位就退出
                    // （实测同样的搜索条件，正常滚完是 300 个）。
                    // 必须先滚一段、并且连着几轮没有新增岗位，footer 才算数。
                    boolean footerVisible = false;
                    Locator footer = page.locator("div#footer, #footer");
                    if (footer.count() > 0 && footer.first().isVisible()) {
                        footerVisible = true;
                    }
                    if (footerVisible && stableTries >= 2) {
                        log.info("【{}】已滚动到底部且连续 {} 轮无新增，判定加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                    // 按视口高度的90%渐进滚动，触发懒加载
                    evaluateBodyWithTimeout(
                            "() => window.scrollBy(0, Math.floor(window.innerHeight * 1.5))",
                            5_000);

                    // 获取卡片数量变化，判断是否需要强制触底
                    Locator cardsProbe = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                    int currentCount = cardsProbe.count();
                    if (currentCount == lastCount) {
                        stableTries++;
                    } else {
                        stableTries = 0;
                    }
                    lastCount = currentCount;

                    if (stableTries >= 3) { // 连续多次无新增，则强制触底一次
                        evaluateBodyWithTimeout(
                                "() => window.scrollTo(0, document.body.scrollHeight)",
                                5_000);
                        // 触底不再等待，继续检测 footer 出现
                    }
                    // 强制触底之后仍然连着好几轮没有新岗位，就认定加载完了。
                    // 不能只靠 footer —— Boss 有些版式根本没有 #footer，只等它就是死循环。
                    if (stableTries >= 8) {
                        log.info("【{}】连续 {} 轮没有新增岗位，判定已加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                } catch (Exception e) {
                    throwIfBrowserSessionClosed(e, "滚动岗位列表");
                    if (isTimeoutError(e)) {
                        ensurePageResponsiveAfterTimeout(e, "岗位列表滚动");
                        log.warn("【{}】岗位列表滚动超时，按当前已加载岗位继续", keyword);
                        break;
                    }
                    if (!isStaleObjectError(e) && !isTimeoutError(e)) {
                        throw e;
                    }
                    staleHits++;
                    if (staleHits > 20) {
                        log.warn("【{}】滚动期间反复出现失效对象异常({}次)，停止继续加载", keyword, staleHits);
                        break;
                    }
                    PlaywrightUtil.sleep(1);
                }
            }
            page.setDefaultTimeout(30000);
            if (!loadedAll) {
                log.warn("【{}】滚动到达 300 轮上限仍未确认加载完毕，按当前已加载的岗位继续", keyword);
            }
            // 统计最终岗位数量
            int loadedCount = countJobCards();
            log.info("【{}】岗位已全部加载，总数:{}", keyword, loadedCount);
            progressCallback.accept("岗位加载完成：" + keyword, 0, loadedCount);

            // 2. 回到页面顶部
            try {
                evaluateBodyWithTimeout("window.scrollTo(0, 0);", 5_000);
            } catch (Exception e) {
                throwIfBrowserSessionClosed(e, "返回岗位列表顶部");
                ensurePageResponsiveAfterTimeout(e, "返回岗位列表顶部");
                log.warn("【{}】岗位列表回到顶部失败，继续处理当前列表: {}", keyword, e.getMessage());
            }
            PlaywrightUtil.sleep(1);

            // 3. 逐个遍历所有岗位（先读列表标题做初筛，通过后再点卡片）
            Locator cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
            int count = countJobCards();
            for (int i = 0; i < count; i++) {
                ensureBrowserSessionOpen("继续处理岗位");
                // 检查是否需要停止
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", i, count);
                    return;
                }
                if (riskStopped) {
                    return;
                }
                if (reachedDailySuccessLimit()) {
                    log.info("已达每日成功打招呼上限 {}，停止当前关键词遍历", dailyGreetLimit());
                    if (progressCallback != null) {
                        progressCallback.accept(
                                "今日成功打招呼已达上限 " + dailyGreetLimit() + "，停止投递",
                                successGreetingCount, dailyGreetLimit());
                    }
                    break;
                }
                Page pageBeforeQuotaWait = page;
                if (!waitForHourlySlotIfNeeded()) {
                    return;
                }
                if (page != pageBeforeQuotaWait) {
                    log.info("Boss账号已轮换，重新加载当前关键词列表：{}", keyword);
                    openJobListWithRetry(keyword, url, cityCode);
                    cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                    count = countJobCards();
                    continue;
                }
                if (detailClicks >= maxDetailClicks()) {
                    log.info("【{}】本关键词已点开 {} 次详情，停止继续点，降低风控", keyword, detailClicks);
                    break;
                }

                // 重新获取卡片，避免元素过期
                cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                Locator card = cards.nth(i);

                // —— 列表初筛：不点卡片，先看标题/公司 ——
                String listJobName = safeCardText(card, JOB_NAME);
                String listCompany = safeCardText(card, COMPANY_NAME);
                String listJobId = extractEncryptJobIdFromCard(card);
                if (listJobId != null && !listJobId.isBlank()
                        && !processedJobKeys.add(playwrightManager.getActiveBossAccountId() + ":" + listJobId)) {
                    log.debug("本轮持续投递已处理过该岗位，跳过 | 公司：{} | 岗位：{}",
                            nullToEmpty(listCompany), nullToEmpty(listJobName));
                    continue;
                }
                String listSalary = resolveListSalary(card, listJobId);
                if (listJobName == null || listJobName.isBlank()) {
                    // 兜底：读整卡文本首行
                    try {
                        String raw = card.innerText();
                        if (raw != null && !raw.isBlank()) {
                            listJobName = raw.lines().map(String::trim).filter(s -> !s.isEmpty()).findFirst().orElse("");
                        }
                    } catch (Exception e) {
                        throwIfBrowserSessionClosed(e, "读取岗位卡片");
                    }
                }

                if (listJobName != null && blackJobs != null && blackJobs.stream().anyMatch(listJobName::contains)) {
                    String term = findMatchedTerm(blackJobs, listJobName);
                    log.info("列表初筛跳过：职位黑名单 | 公司：{} | 岗位：{} | 关键词：{}",
                            nullToEmpty(listCompany), listJobName, term != null ? term : "");
                    continue;
                }
                if (listCompany != null && blackCompanies != null && blackCompanies.stream().anyMatch(listCompany::contains)) {
                    String term = findMatchedTerm(blackCompanies, listCompany);
                    log.info("列表初筛跳过：公司黑名单 | 公司：{} | 岗位：{} | 关键词：{}",
                            listCompany, nullToEmpty(listJobName), term != null ? term : "");
                    continue;
                }

                // 本地硬规则：产品经理/策划/美术等明显不对口，不依赖 AI
                if (isObviouslyMismatchedTitle(listJobName)) {
                    log.info("列表初筛跳过：本地规则不匹配 | 公司：{} | 岗位：{}",
                            nullToEmpty(listCompany), nullToEmpty(listJobName));
                    continue;
                }
                if (isCasualPartTime(listJobName, listSalary, null)) {
                    log.info("列表初筛跳过：兼职/日结 | 公司：{} | 岗位：{} | 薪资：{}",
                            nullToEmpty(listCompany), nullToEmpty(listJobName), nullToEmpty(listSalary));
                    continue;
                }
                // 实习岗：不卡 8～20K（150 元/天可接受）；全职才做月薪硬匹配
                if (!looksLikeInternship(listJobName, listSalary) && isListSalaryOutsideExpected(listSalary)) {
                    int[] expect = resolveExpectedSalaryK();
                    log.info("列表初筛跳过：薪资不在期望范围 | 公司：{} | 岗位：{} | 薪资：{} | 期望：{}-{}K",
                            nullToEmpty(listCompany), nullToEmpty(listJobName), nullToEmpty(listSalary),
                            expect[0], expect[1]);
                    continue;
                }

                // 列表接口/卡片上若已有活跃信息，不合格直接跳过（不点开、不调 AI）
                String listActiveHint = resolveListHrActive(card, listJobId);
                if (listActiveHint != null && !listActiveHint.isBlank() && !isHrActiveAllowed(listActiveHint)) {
                    log.info("列表初筛跳过：HR活跃不在白名单 | 公司：{} | 岗位：{} | 活跃：{} | 要求：{}",
                            nullToEmpty(listCompany), nullToEmpty(listJobName),
                            listActiveHint, config.getDeadStatus());
                    continue;
                }

                // —— 先点开拿 HR 活跃，再决定要不要调 AI（活跃过滤优先，避免白烧 AI） ——
                String previousDomDescription = readJobDescriptionFromDom();
                Response detailResp = clickCardForDetail(cards, i, count);
                detailClicks++;
                PlaywrightUtil.sleep(1);
                boolean greetedThisCard = false;
                try {

                // 统一从请求返回的 JSON 中获取数据并做过滤
                String jobName = null;
                String jobSalary = null;
                java.util.List<String> tags = new java.util.ArrayList<>();
                String jobDesc = null;
                String bossName = null;
                String bossActive = null;
                String bossCompany = null;
                String bossJobTitle = null;
                boolean detailLoaded = false;

                if (detailResp != null) {
                    try {
                        String body = detailResp.text();
                        // 保存原始 JSON 便于调试
                        appendRawJson(body);
                        // 解析并入库（仅在点击卡片触发时执行）
                        processJobDetailJsonAndInsert(body);

                        // 从 JSON 构建用于投递与过滤的字段
                        org.json.JSONObject root = new org.json.JSONObject(body);
                        org.json.JSONObject zpData = root.optJSONObject("zpData");
                        org.json.JSONObject jobInfo = zpData != null ? zpData.optJSONObject("jobInfo") : null;
                        org.json.JSONObject brand = zpData != null ? zpData.optJSONObject("brandComInfo") : null;
                        org.json.JSONObject boss = zpData != null ? zpData.optJSONObject("bossInfo") : null;

                        if (jobInfo != null) {
                            jobName = jobInfo.optString("jobName", "");
                            jobSalary = jobInfo.optString("salaryDesc", "");
                            String city = jobInfo.optString("locationName", "");
                            String exp = jobInfo.optString("experienceName", "");
                            String deg = jobInfo.optString("degreeName", "");
                            if (!city.isEmpty()) tags.add(city);
                            if (!exp.isEmpty()) tags.add(exp);
                            if (!deg.isEmpty()) tags.add(deg);
                            jobDesc = jobInfo.optString("postDescription", "");
                            detailLoaded = true;
                        }

                        if (boss != null) {
                            bossName = boss.optString("name", "");
                            bossActive = boss.optString("activeTimeDesc", "");
                            bossJobTitle = boss.optString("title", "");
                        }

                        if (brand != null) {
                            bossCompany = brand.optString("brandName", "");
                        }
                    } catch (Throwable e) {
                        throwIfBrowserSessionClosed(e, "读取岗位详情");
                        log.warn("点击卡片后解析岗位详情失败：{} | 列表公司：{} | 列表岗位：{}",
                                e.getMessage(), nullToEmpty(listCompany), nullToEmpty(listJobName));
                    }
                }

                // 详情接口没带活跃时，再从右侧详情 DOM 读一次（Boss 常渲染 span.boss-active-time）
                if (bossActive == null || bossActive.isBlank()) {
                    String domActive = readBossActiveFromDom();
                    if (domActive != null && !domActive.isBlank()) {
                        bossActive = domActive;
                    }
                }
                if (jobDesc == null || jobDesc.isBlank()) {
                    String domDescription = readJobDescriptionFromDom();
                    if (domDescription != null && !domDescription.isBlank()
                            && !domDescription.equals(previousDomDescription)) {
                        jobDesc = domDescription;
                        detailLoaded = true;
                        log.info("岗位详情接口超时，已用右侧 DOM 描述继续 | 公司：{} | 岗位：{}",
                                nullToEmpty(listCompany), nullToEmpty(listJobName));
                    }
                }
                if (jobName == null || jobName.isBlank()) {
                    jobName = listJobName;
                }
                if (bossCompany == null || bossCompany.isBlank()) {
                    bossCompany = listCompany;
                }
                if (jobSalary == null || jobSalary.isBlank()) {
                    jobSalary = listSalary;
                }
                // 详情接口失败与薪资不合适是不同的原因，不可混为一谈。
                if (!detailLoaded && (bossActive == null || bossActive.isBlank())) {
                    log.warn("跳过：岗位详情未拉到 | 公司：{} | 岗位：{}",
                            nullToEmpty(bossCompany), nullToEmpty(jobName));
                    continue;
                }
                String descriptionExclusion = findDescriptionExclusion(jobDesc);
                if (descriptionExclusion != null) {
                    log.info("被过滤：岗位详情明确排除 | 公司：{} | 岗位：{} | 命中：{}",
                            nullToEmpty(bossCompany), nullToEmpty(jobName), descriptionExclusion);
                    continue;
                }
                String cohortExclusion = findCohortExclusion(jobName, jobDesc);
                if (cohortExclusion != null) {
                    log.info("被过滤：岗位届别不匹配 | 公司：{} | 岗位：{} | 命中：{}",
                            nullToEmpty(bossCompany), nullToEmpty(jobName), cohortExclusion);
                    continue;
                }
                if (isCasualPartTime(jobName, jobSalary, jobDesc)) {
                    log.info("被过滤：兼职/日结 | 公司：{} | 岗位：{} | 薪资：{}",
                            nullToEmpty(bossCompany), nullToEmpty(jobName), nullToEmpty(jobSalary));
                    continue;
                }
                boolean intern = looksLikeInternship(jobName, jobSalary)
                        || looksLikeInternship(jobName, jobDesc);
                if (intern) {
                    // 实习：日薪如 150 可接受；要看转正/留用/校招等机会
                    if (!hasConversionHint(jobName, jobSalary, jobDesc)) {
                        log.info("被过滤：实习岗且未写转正/留用 | 公司：{} | 岗位：{} | 薪资：{}",
                                nullToEmpty(bossCompany), nullToEmpty(jobName), nullToEmpty(jobSalary));
                        continue;
                    }
                    log.info("保留：实习可转正 | 公司：{} | 岗位：{} | 薪资：{}",
                            nullToEmpty(bossCompany), nullToEmpty(jobName), nullToEmpty(jobSalary));
                } else if (isSalaryNotExpected(jobSalary)) {
                    if (parseJobSalaryToMonthlyK(jobSalary) == null) {
                        log.warn("跳过：详情薪资未公开或无法解析 | 公司：{} | 岗位：{} | 薪资：{}",
                                nullToEmpty(bossCompany), nullToEmpty(jobName),
                                jobSalary == null || jobSalary.isBlank() ? "(未获取)" : jobSalary);
                        continue;
                    }
                    int[] expect = resolveExpectedSalaryK();
                    log.info("被过滤：薪资不在期望范围 | 公司：{} | 岗位：{} | 薪资：{} | 期望：{}-{}K",
                            nullToEmpty(bossCompany), nullToEmpty(jobName), nullToEmpty(jobSalary),
                            expect[0], expect[1]);
                    continue;
                }

                // 过滤（全部基于 JSON 字段），并输出过滤原因
                if (jobName != null && blackJobs != null && blackJobs.stream().anyMatch(jobName::contains)) {
                    String term = findMatchedTerm(blackJobs, jobName);
                    log.info("被过滤：职位黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName, term != null ? term : "");
                    continue;
                }
                // HR活跃白名单：配置了「今日活跃/3日内活跃」等时，只投命中的；未配置则不按活跃过滤
                // 必须先于 AI：不合格岗不再调模型
                if (!isHrActiveAllowed(bossActive)) {
                    log.info("被过滤：HR活跃状态不在白名单 | 公司：{} | 岗位：{} | 活跃：{} | 要求：{}",
                            bossCompany != null ? bossCompany : "",
                            jobName != null ? jobName : "",
                            bossActive == null || bossActive.isBlank() ? "(空)" : bossActive,
                            config.getDeadStatus());
                    continue;
                }
                if (bossCompany != null && blackCompanies != null && blackCompanies.stream().anyMatch(bossCompany::contains)) {
                    String term = findMatchedTerm(blackCompanies, bossCompany);
                    log.info("被过滤：公司黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany, jobName != null ? jobName : "", term != null ? term : "");
                    continue;
                }
                if (bossJobTitle != null && blackRecruiters != null && blackRecruiters.stream().anyMatch(bossJobTitle::contains)) {
                    String term = findMatchedTerm(blackRecruiters, bossJobTitle);
                    log.info("被过滤：招聘者黑名单命中 | 公司：{} | 岗位：{} | 招聘者：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", bossJobTitle, term != null ? term : "");
                    continue;
                }

                // HR 已合格后才用 AI 看标题（避免对死人岗烧 token/等待）
                String titleForAi = (jobName != null && !jobName.isBlank()) ? jobName : listJobName;
                String companyForAi = (bossCompany != null && !bossCompany.isBlank()) ? bossCompany : listCompany;
                String salaryForAi = (jobSalary != null && !jobSalary.isBlank()) ? jobSalary : listSalary;
                if (Boolean.TRUE.equals(config.getEnableAI())
                        && titleForAi != null && !titleForAi.isBlank()) {
                    ScreenResult screen = preScreenJobTitleByAi(titleForAi, companyForAi, salaryForAi, keyword);
                    if (screen == ScreenResult.REJECT) {
                        log.info("被过滤：AI判定标题不匹配 | 公司：{} | 岗位：{} | 薪资：{}",
                                nullToEmpty(companyForAi), titleForAi, nullToEmpty(salaryForAi));
                        continue;
                    }
                    if (screen == ScreenResult.STOPPED) {
                        break;
                    }
                }

                // 创建Job对象（全部基于 JSON 字段）
                Job job = new Job();
                job.setJobName(jobName != null ? jobName : "");
                job.setSalary(jobSalary != null ? jobSalary : "");
                job.setJobArea(String.join(", ", tags));
                job.setCompanyName(bossCompany != null ? bossCompany : "");
                job.setRecruiter(bossName != null ? bossName : "");
                job.setJobInfo(jobDesc != null ? jobDesc : "");

                // 输出
                if (reachedDailySuccessLimit()) {
                    log.info("已达每日成功打招呼上限 {}，停止当前关键词遍历", dailyGreetLimit());
                    if (progressCallback != null) {
                        progressCallback.accept(
                                "今日成功打招呼已达上限 " + dailyGreetLimit() + "，停止投递",
                                successGreetingCount, dailyGreetLimit());
                    }
                    break;
                }
                progressCallback.accept(
                        String.format("正在投递：%s（今日成功 %d/%d）",
                                jobName, successGreetingCount, dailyGreetLimit()),
                        i + 1, count);
                // 单个岗位失败绝不能冒泡到关键词级 catch，否则 300 个岗位会整批跳过
                boolean ok = false;
                try {
                    ok = resumeSubmission(keyword, job);
                } catch (Exception submitEx) {
                    throwIfBrowserSessionClosed(submitEx, "发送打招呼");
                    if (isStaleObjectError(submitEx)) {
                        log.warn("投递时遇到失效 frame/上下文，跳过本岗位继续 | 公司：{} | 岗位：{} | {}",
                                job.getCompanyName(), job.getJobName(), submitEx.getMessage());
                    } else {
                        log.error("投递本岗位异常，跳过继续 | 公司：{} | 岗位：{} | {}",
                                job.getCompanyName(), job.getJobName(), submitEx.getMessage(), submitEx);
                    }
                }
                if (ok) {
                    postCount++;
                    successGreetingCount++;
                    greetingTimestamps.addLast(System.currentTimeMillis());
                    bossQuotaService.recordSuccess(playwrightManager.getActiveBossAccountId());
                    greetedThisCard = true;
                    log.info("今日成功打招呼进度 {}/{}", successGreetingCount, dailyGreetLimit());
                } else {
                    log.info("本岗位未打招呼，继续下一张 | 进度 {}/{}", i + 1, count);
                }

                // 为避免点击下面的卡片触发页面刷新：在点击5个卡片之后，每次点击后适度下滑
                try {
                    if (i >= 5) {
                        evaluateBodyWithTimeout("window.scrollBy(0, 140);", 3_000);
                        PlaywrightUtil.sleep(1);
                    }
                } catch (Throwable e) {
                    throwIfBrowserSessionClosed(e, "滚动岗位列表");
                }
                } finally {
                    // 过滤跳过也必须冷却：以前 continue 会绕过停顿，连点详情最容易封号
                    coolDownAfterCard(greetedThisCard);
                    stopIfAccountRestricted(keyword);
                }
                if (riskStopped) {
                    return;
                }
            }
            log.info("【{}】本关键词成功打招呼数量:{}，今日累计:{}/{}",
                    keyword, postCount, successGreetingCount, dailyGreetLimit());
            } catch (Exception e) {
                if (isStopRequested()) {
                    if (progressCallback != null) {
                        progressCallback.accept("用户取消投递", 0, 0);
                    }
                    return;
                }
                throwIfBrowserSessionClosed(e, "处理关键词");
                ensurePageResponsiveAfterTimeout(e, "处理关键词失败后");
                // 关键词处理期间的异常属于“关键词级”。若当前页连有效岗位列表都不是，
                // 就不能把它当作某个关键词的业务失败后跳到下一个关键词，否则整轮会在
                // 错误页/空白页上继续假装运行。页面正常时才会进入真正的业务失败分支。
                validateCurrentPage(BossPageState.Stage.JOB_LIST, "处理关键词失败后");
                if (isCancelledPlaywrightError(e)) {
                    if (progressCallback != null) {
                        progressCallback.accept("用户取消投递", 0, 0);
                    }
                    return;
                }
                log.error("【{}】处理失败，跳过该关键词继续下一个：{}", keyword, e.getMessage(), e);
                if (progressCallback != null) {
                    progressCallback.accept("关键词[" + keyword + "]失败已跳过：" + e.getMessage(), 0, 0);
                }
            }
            // 只有后面还有关键词时才暂停；最后一个关键词结束后不再空等。
            if (keywordIndex + 1 < keywords.size()) {
                pauseBetweenKeywords(keyword);
            }
        }
    }

    /**
     * 解析岗位详情 JSON 并进行入库与黑名单处理（只在点击卡片时调用）。
     */
    private void processJobDetailJsonAndInsert(String body) {
        if (body == null || body.isEmpty()) return;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return;

            JSONObject jobInfo = zpData.optJSONObject("jobInfo");
            JSONObject brand = zpData.optJSONObject("brandComInfo");
            JSONObject bossInfo = zpData.optJSONObject("bossInfo");
            if (jobInfo == null) return;

            String encryptId = jobInfo.optString("encryptId", null);
            String encryptUserId = jobInfo.optString("encryptUserId", null);
            if (encryptUserId == null && bossInfo != null) {
                // 兼容部分页面字段落在 bossInfo 内
                encryptUserId = bossInfo.optString("encryptUserId", null);
                if (encryptUserId == null) {
                    // 进一步兼容可能的字段命名
                    encryptUserId = bossInfo.optString("encryptBossId", null);
                }
            }
            if (encryptId != null && encryptUserId != null) {
                encryptIdToUserId.put(encryptId, encryptUserId);
            }

            com.getjobs.application.entity.BossJobDataEntity entity = new com.getjobs.application.entity.BossJobDataEntity();
            entity.setJobName(jobInfo.optString("jobName", null));
            entity.setSalary(jobInfo.optString("salaryDesc", null));
            entity.setLocation(jobInfo.optString("locationName", null));
            entity.setExperience(jobInfo.optString("experienceName", null));
            entity.setDegree(jobInfo.optString("degreeName", null));
            entity.setJobDescription(jobInfo.optString("postDescription", null));
            entity.setRecruitmentStatus(jobInfo.optString("jobStatusDesc", null));
            entity.setCompanyAddress(jobInfo.optString("address", null));
            entity.setEncryptId(encryptId);
            entity.setEncryptUserId(encryptUserId);

            entity.setCompanyName(brand != null ? brand.optString("brandName", null) : null);
            entity.setIndustry(brand != null ? brand.optString("industryName", null) : null);
            entity.setIntroduce(brand != null ? brand.optString("introduce", null) : null);
            entity.setFinancingStage(brand != null ? brand.optString("stageName", null) : null);
            entity.setCompanyScale(brand != null ? brand.optString("scaleName", null) : null);

            entity.setHrName(bossInfo != null ? bossInfo.optString("name", null) : null);
            entity.setHrPosition(bossInfo != null ? bossInfo.optString("title", null) : null);
            entity.setHrActiveStatus(bossInfo != null ? bossInfo.optString("activeTimeDesc", null) : null);

            if (encryptId != null && !encryptId.isEmpty()) {
                entity.setJobUrl("https://www.zhipin.com/job_detail/" + encryptId + ".html");
            }

            // 黑名单处理
            boolean filtered = false;
            String companyName = entity.getCompanyName() != null ? entity.getCompanyName() : "";
            String positionName = entity.getJobName() != null ? entity.getJobName() : "";
            String hrPosition = entity.getHrPosition() != null ? entity.getHrPosition() : "";
            try {
                if (blackCompanies != null && blackCompanies.stream().anyMatch(companyName::contains)) filtered = true;
                if (!filtered && blackJobs != null && blackJobs.stream().anyMatch(positionName::contains)) filtered = true;
                if (!filtered && blackRecruiters != null && blackRecruiters.stream().anyMatch(hrPosition::contains)) filtered = true;
            } catch (Throwable ignore) {}

            // HR活跃白名单过滤（不在白名单仍入库，标记已过滤）
            if (!filtered && !isHrActiveAllowed(entity.getHrActiveStatus())) {
                filtered = true;
            }

            entity.setDeliveryStatus(filtered ? "已过滤" : "未投递");

            // 入库（若不存在），优先以 encrypt_id + encrypt_user_id 去重；若 userId 缺失，则以 encrypt_id 去重
            if (encryptId != null) {
                try {
                    boolean exists = false;
                    if (encryptUserId != null) {
        exists = bossService.existsBossJob(encryptId, encryptUserId);
                    } else {
        exists = bossService.existsBossJobByEncryptId(encryptId);
                    }
                    if (!exists) {
        bossService.insertBossJob(entity);
                        log.debug("岗位入库：{} | 公司：{} | HR：{} | 状态：{}", entity.getJobName(), entity.getCompanyName(), entity.getHrName(), entity.getDeliveryStatus());
                    }
                } catch (Exception e) {
                    log.warn("岗位入库失败：{}", e.getMessage());
                }
            }
        } catch (Throwable e) {
            log.debug("解析岗位详情 JSON 失败：{}", e.getMessage());
        }
    }

    public String decodeSalary(String text) {
        return BossSalaryText.normalize(text);
    }

    // 安全获取单个文本内容
    public String safeText(Locator root, String selector) {
        Locator node = root.locator(selector);
        try {
            if (node.count() > 0 && node.innerText() != null) {
                return node.innerText().trim();
            }
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取页面文本");
        }
        return "";
    }

    // 安全获取多个文本内容
    public List<String> safeAllText(Locator root, String selector) {
        try {
            return root.locator(selector).allInnerTexts();
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取页面文本列表");
            return new ArrayList<>();
        }
    }

    // Boss姓名+活跃状态拆分
    public String[] splitBossName(String raw) {
        String[] bossParts = raw.trim().split("\\s+");
        String bossName = bossParts[0];
        String bossActive = bossParts.length > 1 ? String.join(" ", Arrays.copyOfRange(bossParts, 1, bossParts.length)) : "";
        return new String[]{bossName, bossActive};
    }

    // Boss公司+职位拆分
    public String[] splitBossTitle(String raw) {
        String[] parts = raw.trim().split(" · ");
        String company = parts[0];
        String job = parts.length > 1 ? parts[1] : "";
        return new String[]{company, job};
    }

    // 匹配命中词条（用于日志输出过滤原因）
    private String findMatchedTerm(java.util.Collection<String> patterns, String text) {
        if (patterns == null || text == null) return null;
        try {
            for (String p : patterns) {
                if (p != null && !p.isEmpty() && text.contains(p)) {
                    return p;
                }
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    public static String buildSearchUrl(BossConfig config, String cityCode) {
        String baseUrl = "https://www.zhipin.com/web/geek/jobs";
        if (config == null) {
            return baseUrl;
        }
        List<String> params = new ArrayList<>();
        // 「不限」(code=0) 不能省略 city：省略后 Boss 会用账号/首页默认城市（如广州）
        addParam(params, JobUtils.appendParam("city", resolveBossCityCode(cityCode)));
        addParam(params, JobUtils.appendParam("jobType", config.getJobType()));
        addParam(params, JobUtils.appendListParam("salary", config.getSalary()));
        addParam(params, JobUtils.appendListParam("experience", config.getExperience()));
        addParam(params, JobUtils.appendListParam("degree", config.getDegree()));
        addParam(params, JobUtils.appendListParam("scale", config.getScale()));
        addParam(params, JobUtils.appendListParam("industry", config.getIndustry()));
        addParam(params, JobUtils.appendListParam("stage", config.getStage()));
        if (params.isEmpty()) {
            return baseUrl;
        }
        return baseUrl + "?" + String.join("&", params);
    }

    /**
     * 将配置里的城市码转成 Boss URL 可用的 city 参数。
     * 不限/空 → 全国(100010000)。
     */
    static String resolveBossCityCode(String cityCode) {
        if (cityCode == null || cityCode.trim().isEmpty()
                || Objects.equals(com.getjobs.worker.utils.Constant.UNLIMITED_CODE, cityCode.trim())) {
            return com.getjobs.worker.utils.Constant.BOSS_NATIONWIDE_CITY_CODE;
        }
        return cityCode.trim();
    }

    private static void addParam(List<String> params, String param) {
        if (param == null || param.isEmpty()) {
            return;
        }
        params.add(param.startsWith("&") ? param.substring(1) : param);
    }

    private String getSearchUrl(String cityCode) {
        return buildSearchUrl(config, cityCode);
    }

    /**
     * 进入岗位列表页。
     * <p>
     * 优先模拟真人路径：回首页 -> 在搜索框里逐字输入关键词 -> 点搜索按钮，
     * 而不是冷启动直接把拼好的列表页 URL 丢给浏览器。
     * <p>
     * UI 搜索只能带上关键词和首页当前城市，config 里的城市/薪资/经验等筛选项仍然只能靠 URL，
     * 所以落地之后如果条件对不上，会再做一次同标签页跳转 —— 此时已经是热会话 + 同源 referer，
     * 和冷启动直闯不是一回事。UI 搜索任何一步失败都会退回原来的直接跳转，不影响主流程。
     */
    private void openJobList(String keyword, String targetUrl, String cityCode) {
        boolean uiSearchDone = USE_UI_SEARCH && searchFromHomePage(keyword);
        if (!uiSearchDone) {
            navigateToJobList(targetUrl);
        } else if (needsUrlFilters(targetUrl, cityCode)) {
            log.info("【{}】UI搜索已落地，补充筛选条件跳转：{}", keyword, targetUrl);
            navigateToJobList(targetUrl);
        }
        warnIfSecurityCheck(keyword);
    }

    /**
     * 在 Boss 首页搜索框里做一次真实的 UI 搜索。
     *
     * @return 是否成功落到岗位列表页
     */
    private boolean searchFromHomePage(String keyword) {
        try {
            String current = page.url();
            if (current == null || !current.startsWith(BOSS_HOME_URL) || current.contains("/web/geek/")) {
                navigateTo(BOSS_HOME_URL);
            }
            // 首页落地后还会自己跳一次（/shanghai/?seoRefer=index 之类），
            // 不等它跳完就找搜索框，会卡在 "waiting for navigation to finish" 直到超时
            waitForPageSettled();

            Locator input = page.locator(HOME_SEARCH_INPUT).first();
            input.waitFor(new Locator.WaitForOptions().setTimeout(10_000));
            input.click();
            input.fill("");
            // 逐字输入，模拟真人打字节奏；一次性 fill 在输入行为层面太干净了
            input.pressSequentially(keyword, new Locator.PressSequentiallyOptions().setDelay(140));
            PlaywrightUtil.sleep(1);

            Locator searchBtn = page.locator(HOME_SEARCH_BUTTON).first();
            if (searchBtn.count() > 0) {
                searchBtn.click();
            } else {
                input.press("Enter");
            }
            // 表单提交是当前标签页跳转；若 Boss 改成新开标签页，这里会超时并退回直接跳转
            page.waitForURL("**/web/geek/jobs**", new Page.WaitForURLOptions().setTimeout(15_000));
            log.info("【{}】已通过首页搜索框进入岗位列表：{}", keyword, page.url());
            return true;
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "首页搜索");
            log.warn("【{}】首页UI搜索失败，退回直接跳转：{}", keyword, e.getMessage());
            return false;
        }
    }

    /**
     * UI 搜索落地后，判断还需不需要用 URL 把筛选条件补上。
     */
    private boolean needsUrlFilters(String targetUrl, String cityCode) {
        String landed = page.url();
        if (landed == null) {
            return true;
        }
        // 首页搜索用的是首页当前城市，不一定等于配置里的城市（不限→全国）
        String resolvedCity = resolveBossCityCode(cityCode);
        if (!landed.contains("city=" + resolvedCity)) {
            return true;
        }
        // 除 city/query 外还有别的筛选项（薪资、经验、学历……），UI 搜索带不上
        int queryStart = targetUrl.indexOf('?');
        if (queryStart < 0) {
            return false;
        }
        for (String param : targetUrl.substring(queryStart + 1).split("&")) {
            int eq = param.indexOf('=');
            String name = eq < 0 ? param : param.substring(0, eq);
            String value = eq < 0 ? "" : param.substring(eq + 1);
            if (value.isEmpty() || "city".equals(name) || "query".equals(name)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private void navigateToJobList(String url) {
        navigateTo(url);
    }

    /**
     * 导航并重试一次。
     * <p>
     * Boss 页面自己会做客户端跳转，撞上时 Playwright 报 net::ERR_ABORTED；
     * 这类失败重试一次基本就过了，不该让整个投递任务因此中止。
     */
    private void navigateTo(String url) {
        try {
            navigateWithoutActivation(url);
        } finally {
            tuckBrowserAway();
        }
    }

    private void navigateWithoutActivation(String url) {
        // Boss 的 SPA 在网络不佳或被限流时，15 秒常常不够，之前实测连着两次都超时
        Page.NavigateOptions options = new Page.NavigateOptions()
                .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)
                .setTimeout(45_000);
        try {
            page.navigate(url, options);
        } catch (Exception first) {
            // 导航期间页面自己又跳了一次时，Playwright 会抛 "Object doesn't exist: request@/frame@"，
            // 但页面其实已经到位了。先看落地 URL，别白白重试一遍。
            if (landedOn(url)) {
                log.debug("导航报了失效对象异常但页面已到位，忽略：{}", first.getMessage());
                settleAfterNavigation();
                return;
            }
            log.warn("导航失败，1秒后重试一次：{} | {}", url, first.getMessage());
            PlaywrightUtil.sleep(1);
            try {
                page.navigate(url, options);
            } catch (Exception second) {
                if (!landedOn(url)) {
                    throw second;
                }
                log.debug("重试同样报失效对象异常但页面已到位，忽略：{}", second.getMessage());
            }
        }
        settleAfterNavigation();
    }

    /**
     * 判断页面是否已经落在目标地址上（只比较路径，查询参数会被 Boss 改写）。
     */
    private boolean landedOn(String targetUrl) {
        try {
            String current = page.url();
            if (current == null) {
                return false;
            }
            String targetPath = targetUrl.split("\\?")[0];
            return current.startsWith(targetPath);
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "确认导航结果");
            return false;
        }
    }

    /**
     * 等页面真正稳定下来再继续。
     * <p>
     * DOMCONTENTLOADED 返回之后 Boss 还会自己做客户端跳转，此时 frame 被替换，
     * 后续任何 locator 调用都会报 "Object doesn't exist: frame@..."。
     */
    private void settleAfterNavigation() {
        waitForPageSettled();
    }

    /**
     * 等页面进入 domcontentloaded，最多等 {@value #LOAD_STATE_TIMEOUT} 毫秒。
     * <p>
     * 两个坑都踩过了：
     * 一是不能等 LOAD/NETWORKIDLE —— Boss 是 SPA + WebSocket 长连接，这两个状态可能永远不到；
     * 二是必须显式给超时 —— 不给超时就是无限期挂起，而"卡住"不是异常，
     * 外面包 try/catch 完全没用（实测把线程挂了两分钟以上还在等）。
     */
    private void waitForPageSettled() {
        try {
            page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED,
                    new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "等待页面加载");
            ensurePageResponsiveAfterTimeout(e, "等待页面加载");
            log.warn("页面加载状态等待超时，但页面仍可响应，继续使用当前已加载内容: {}",
                    e.getMessage());
        }
        PlaywrightUtil.sleep(2);
        validateCurrentPage(BossPageState.Stage.GENERIC_BOSS, "页面加载");
    }

    /**
     * 页面加载超时本身不一定是致命故障，但必须证明页面主线程还能响应。
     * 浏览器已经关闭或页面脚本完全没有响应时，继续点岗位只会制造新的假点击，
     * 因此应立即终止本次投递，等待用户重新启动浏览器后再继续。
     */
    private void ensurePageResponsiveAfterTimeout(Throwable original, String phase) {
        throwIfBrowserSessionClosed(original, phase);
        try {
            validateCurrentPage(BossPageState.Stage.GENERIC_BOSS, phase + "超时后");
            log.debug("{}超时后页面健康检查通过，页面仍可继续", phase);
        } catch (Exception healthCheckError) {
            throwIfBrowserSessionClosed(healthCheckError, phase + "健康检查");
            if (healthCheckError instanceof BrowserPageInvalidException pageInvalid) {
                throw pageInvalid;
            }
            throw new BrowserSessionClosedException(
                    "浏览器页面无响应，本次投递已停止；请重新打开浏览器后，再点击开始投递", healthCheckError);
        }
    }

    /**
     * 按业务阶段验证页面，而不是只判断 readyState。
     *
     * <p>页面加载失败时 Chrome 仍可能显示一张 readyState=complete 的错误页；
     * 若这里不识别，外层关键词 catch 会继续扫描后续关键词，整轮日志看起来像正常，
     * 实际一个岗位也没有处理。因此明确的浏览器/网络/登录/验证页故障必须抛致命异常；
     * 页面仍在加载或业务 DOM 暂时未出现时，继续走各业务阶段原有的等待逻辑。</p>
     */
    private void validateCurrentPage(BossPageState.Stage stage, String phase) {
        validatePage(page, stage, phase);
    }

    private void validatePage(Page targetPage, BossPageState.Stage stage, String phase) {
        if (targetPage == null) {
            throw new BrowserPageInvalidException(
                    phase + "失败：浏览器页面不存在。本次投递已终止，请重新点击开始投递");
        }
        BossPageState.Snapshot snapshot = null;
        BossPageState.Status status = null;
        Exception lastProbeError = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                snapshot = BossPageState.inspect(targetPage);
                status = BossPageState.classify(stage, snapshot);
                break;
            } catch (Exception e) {
                throwIfBrowserSessionClosed(e, phase + "页面健康检查");
                lastProbeError = e;
                if (isStaleObjectError(e) && attempt < 2) {
                    PlaywrightUtil.sleep(1);
                    continue;
                }
                if (BossPageState.isNavigationInProgressTimeout(e)) {
                    String currentUrl = safePageUrl(targetPage);
                    BossPageState.Snapshot pendingSnapshot =
                            BossPageState.navigationInProgress(currentUrl);
                    BossPageState.Status pendingStatus =
                            BossPageState.classify(stage, pendingSnapshot);
                    if (!BossPageState.isFatal(pendingStatus)) {
                        log.warn("{}检测到BOSS页面仍在二次导航，URL仍可用，不终止本轮；"
                                        + "交给后续业务等待 | 阶段：{} | URL：{}",
                                phase, stage.label(), currentUrl);
                        return;
                    }
                    snapshot = pendingSnapshot;
                    status = pendingStatus;
                    break;
                }
                throw new BrowserPageInvalidException(
                        phase + "失败：无法读取页面状态（" + nullToEmpty(e.getMessage())
                                + "）。本次投递已终止，请检查浏览器和 BOSS 页面后重新开始",
                        e);
            }
        }
        if (snapshot == null || status == null) {
            throw new BrowserPageInvalidException(
                    phase + "失败：页面健康检查没有结果。本次投递已终止，请重新开始",
                    lastProbeError);
        }

        if (BossPageState.isFatal(status)) {
            if (status == BossPageState.Status.SECURITY_VERIFY) {
                riskStopped = true;
            }
            String message = BossPageState.fatalMessage(stage, status, snapshot);
            log.error("{}页面校验失败 | 阶段：{} | 状态：{} | URL：{}",
                    phase, stage.label(), status, safePageUrl(targetPage));
            if (progressCallback != null) {
                progressCallback.accept(message, 0, 0);
            }
            throw new BrowserPageInvalidException(message, status);
        }
        if (status == BossPageState.Status.VALID) {
            log.debug("{}页面校验通过 | 阶段：{} | URL：{}",
                    phase, stage.label(), safePageUrl(targetPage));
        } else {
            log.debug("{}页面内容暂未就绪，但浏览器环境正常，继续原有等待 | 阶段：{} | 状态：{} | URL：{}",
                    phase, stage.label(), status, safePageUrl(targetPage));
        }
    }

    /**
     * 判断是不是 Playwright 的"对象已失效"异常。
     * <p>
     * 页面频繁增删 frame 时，Playwright Java 在派发事件时会引用到已经销毁的对象，
     * 抛 "Object doesn't exist: frame@..."。这个异常和当时在飞的那个调用没有因果关系，
     * 连接本身仍然可用，重试即可。
     */
    private static boolean isStaleObjectError(Throwable e) {
        while (e != null) {
            String message = e.getMessage();
            if (message != null) {
                // 页面在动时 Playwright 协议对象会瞬间失效，跟这次点击/计数没有因果关系，重试即可：
                // - Object doesn't exist: frame@/request@
                // - Cannot find parent object request@... to create response@...
                // - Execution context was destroyed
                if (message.contains("Object doesn't exist")
                        || message.contains("Cannot find parent object")
                        || message.contains("Cannot find object")
                        || message.contains("Execution context was destroyed")) {
                    return true;
                }
            }
            e = e.getCause();
        }
        return false;
    }


    private static boolean isTimeoutError(Throwable e) {
        while (e != null) {
            String message = e.getMessage();
            if (message != null && (message.contains("Timeout") || message.contains("timeout") || message.contains("timed out"))) {
                return true;
            }
            e = e.getCause();
        }
        return false;
    }

    /**
     * 页面脚本超时与浏览器关闭是两类完全不同的故障。
     * 页面仍在时可以继续使用已加载数据；页面、上下文或浏览器关闭时必须立即终止任务。
     */
    static boolean isBrowserSessionClosedError(Throwable e) {
        while (e != null) {
            if (e instanceof BrowserSessionClosedException
                    || "com.microsoft.playwright.impl.TargetClosedError".equals(e.getClass().getName())) {
                return true;
            }
            String message = e.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase(Locale.ROOT);
                if (normalized.contains("target page, context or browser has been closed")
                        || normalized.contains("browser has been closed")
                        || normalized.contains("page has been closed")
                        || normalized.contains("context has been closed")
                        || normalized.contains("target closed")
                        || normalized.contains("browser closed")
                        || normalized.contains("browser has disconnected")
                        || normalized.contains("playwright connection closed")
                        || normalized.contains("failed to read message")) {
                    return true;
                }
            }
            e = e.getCause();
        }
        return false;
    }

    private void ensureBrowserSessionOpen(String phase) {
        if (!playwrightManager.isInitialized()) {
            log.error("{}时浏览器会话不可用，拒绝继续自动化", phase);
            throw new BrowserSessionClosedException(
                    "浏览器已退出，本次投递已停止；请重新点击开始投递以重建浏览器");
        }
    }

    private void throwIfBrowserSessionClosed(Throwable e, String phase) {
        if (e instanceof BrowserPageInvalidException pageInvalid) {
            throw pageInvalid;
        }
        if (isBrowserSessionClosedError(e) || !playwrightManager.isInitialized()) {
            log.error("{}时检测到浏览器会话已关闭，立即终止本次投递，不再继续后续关键词", phase);
            throw new BrowserSessionClosedException(
                    "浏览器已退出，本次投递已停止；请重新点击开始投递以重建浏览器", e);
        }
    }

    private boolean isStopRequested() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private static boolean isCancelledPlaywrightError(Throwable e) {
        while (e != null) {
            if (e instanceof InterruptedException
                    || e instanceof java.util.concurrent.CancellationException) {
                return true;
            }
            String message = e.getMessage();
            if (message != null && (message.contains("Playwright任务已取消")
                    || message.contains("Failed to read message"))) {
                return true;
            }
            e = e.getCause();
        }
        return false;
    }

    /**
     * 进入岗位列表并等列表渲染出来，整段带重试。
     * Boss 首页/列表页在登录态下会连着跳好几次，一次失败很正常。
     */
    private void openJobListWithRetry(String keyword, String targetUrl, String cityCode) {
        // 只重试一次：每次都要走导航(最长45秒×2) + 等列表(15秒×3)，
        // 试三轮的话一个关键词失败要耗掉好几分钟，界面上看着就是"卡住不动"
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                openJobList(keyword, targetUrl, cityCode);
                if (riskStopped) {
                    throw new IllegalStateException("Boss安全校验已触发，停止列表加载重试");
                }
                waitForJobList();
                return;
            } catch (RuntimeException e) {
                if (riskStopped) {
                    throw new IllegalStateException("Boss安全校验已触发，停止列表加载重试");
                }
                throwIfBrowserSessionClosed(e, "打开岗位列表");
                ensurePageResponsiveAfterTimeout(e, "打开岗位列表");
                last = e;
                log.warn("【{}】进入岗位列表失败（第{}/2次）：{}", keyword, attempt,
                        e.getMessage() == null ? e.toString() : e.getMessage().split("\n")[0]);
                if (attempt < 2) {
                    PlaywrightUtil.sleep(3);
                }
            }
        }
        // 两次导航都没有正常返回时，不能只看“浏览器连接还在”就继续下一个关键词。
        // 必须确认当前页面已经落在有效岗位列表（空结果页也算有效），否则整轮终止。
        validateCurrentPage(BossPageState.Stage.JOB_LIST, "进入岗位列表重试耗尽");
        if (last != null) {
            log.warn("【{}】导航调用曾报错，但当前岗位列表页面健康检查通过，继续处理", keyword);
        }
    }

    /**
     * 统计当前列表里的岗位卡片数量，对失效对象异常做重试。
     */
    private int countJobCards() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return page.locator(JOB_LIST_SELECTOR).count();
            } catch (Exception e) {
                throwIfBrowserSessionClosed(e, "统计岗位数量");
                if (isStaleObjectError(e) && attempt < 3) {
                    PlaywrightUtil.sleep(1);
                    validateCurrentPage(BossPageState.Stage.JOB_LIST, "统计岗位数量重试前");
                    continue;
                }
                validateCurrentPage(BossPageState.Stage.JOB_LIST, "统计岗位数量失败后");
                throw new BrowserPageInvalidException(
                        "岗位列表页面仍存在，但无法读取岗位数量（"
                                + nullToEmpty(e.getMessage())
                                + "）。本次投递已终止，请检查 BOSS 页面后重新开始",
                        e);
            }
        }
        validateCurrentPage(BossPageState.Stage.JOB_LIST, "统计岗位数量重试耗尽");
        throw new BrowserPageInvalidException(
                "岗位列表页面无法稳定读取岗位数量。本次投递已终止，请检查 BOSS 页面后重新开始");
    }

    /**
     * 等待岗位列表容器出现，带重试。
     * 页面在这期间可能还在跳转，一次失败不代表真的没有列表。
     */
    private void waitForJobList() {
        // Boss 改版频繁，推荐页和搜索结果页的容器类名不一样。
        // 用逗号把候选选择器拼成一个，让 Playwright 一次性等"任意一个先出现"，
        // 不要逐个 8 秒串行试 —— 那样一轮就要 48 秒，页面正常时也慢得像卡死。
        String containers = String.join(", ",
                "ul.rec-job-list",
                "ul.job-list-box",
                ".job-list-box",
                ".search-job-result",
                "li.job-card-box",
                "li.job-card-wrapper",
                ".job-empty-wrapper",
                ".empty-wrapper",
                ".job-list-empty",
                ".search-empty");

        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                page.waitForSelector(containers,
                        new Page.WaitForSelectorOptions().setTimeout(15_000));
                validateCurrentPage(BossPageState.Stage.JOB_LIST, "等待岗位列表");
                log.info("岗位列表容器已出现（第{}次尝试）", attempt);
                return;
            } catch (Exception e) {
                throwIfBrowserSessionClosed(e, "等待岗位列表");
                log.warn("等待岗位列表失败（第{}/3次），当前页面: {}", attempt, safeUrl());
                settleAfterNavigation();
            }
        }
        validateCurrentPage(BossPageState.Stage.JOB_LIST, "等待岗位列表");
        dumpListPageStructure();
        throw new IllegalStateException("岗位列表始终未出现，当前页面: " + safeUrl());
    }

    private String safeUrl() {
        try {
            return page.url();
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取页面地址");
            return "(取不到URL)";
        }
    }

    /**
     * 列表容器一个都没命中时，把页面上的候选列表结构打出来，方便修选择器。
     */
    private void dumpListPageStructure() {
        try {
            Object info = page.locator("body").evaluate("""
                    () => {
                      const uls = Array.from(document.querySelectorAll('ul,div'))
                        .filter(el => el.className && typeof el.className === 'string'
                                   && /job|list|rec/i.test(el.className))
                        .slice(0, 15)
                        .map(el => el.tagName.toLowerCase() + '.' + el.className.trim().replace(/\\s+/g, '.')
                                 + ' (children=' + el.childElementCount + ')');
                      return { title: document.title, url: location.href, candidates: uls };
                    }""", null, new Locator.EvaluateOptions().setTimeout(5_000));
            log.warn("列表页结构快照: {}", info);
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取岗位列表结构");
            log.warn("抓取列表页结构失败: {}", e.getMessage());
        }
    }

    /**
     * 落地后检查是否被弹到风控/验证页，日志里能直接看出是哪一步触发的。
     */
    private void warnIfSecurityCheck(String keyword) {
        // 不只检查 URL：Chrome 断网页、空白页和错误页也可能保留 BOSS 域名。
        // validateCurrentPage 会把安全验证、登录失效、网络错误和非 BOSS 页面统一终止。
        validateCurrentPage(BossPageState.Stage.GENERIC_BOSS, "进入岗位列表[" + keyword + "]");
    }

    /**
     * 备注：目前Boss无法通过新标签页打开立即沟通按钮，所以只能点击更多详情，然后从更多详情里打开聊天按钮
     */
    @SneakyThrows
    private boolean resumeSubmission(String keyword, Job job) {
        // 若收到停止指令，直接短路返回
        if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            log.info("停止指令已触发，跳过投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }
        // 调试模式：仅遍历不投递
        if (Boolean.TRUE.equals(config.getDebugger())) {
            log.info("调试模式：仅遍历岗位，不投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }
        validateCurrentPage(BossPageState.Stage.JOB_LIST, "投递前检查岗位列表");

        // 1. 查找"查看更多信息"按钮（必须存在且新开页）
        log.info("进入投递流程：查找更多信息入口 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
        Locator moreInfoBtn = page.locator("a.more-job-btn");
        if (moreInfoBtn.count() == 0) {
            log.warn("未找到\"查看更多信息\"按钮，跳过...");
            return false;
        }
        // 强制用js新开tab
        String href = moreInfoBtn.first().getAttribute("href");
        if (href == null || !href.startsWith("/job_detail/")) {
            log.warn("未获取到岗位详情链接，跳过...");
            return false;
        }
        String detailUrl = "https://www.zhipin.com" + href;
        // 2. 在新窗口打开详情页（Boss SPA 会频繁换 frame，navigate 可能撞上瞬时失效对象）
        log.info("开始打开岗位详情页 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
        Page detailPage = openDetailPageWithRetry(detailUrl, job);
        if (detailPage == null) {
            return false;
        }
        log.info("岗位详情页已打开 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
        PlaywrightUtil.sleep(1);

        // 3. 查找"立即沟通"按钮
        Locator chatBtn = detailPage.locator("a.btn-startchat, a.op-btn-chat");
        boolean foundChatBtn = false;
        for (int i = 0; i < 5; i++) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                log.info("停止指令已触发，结束查找聊天按钮 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                try { detailPage.close(); } catch (Exception ignore) {}
                return false;
            }
            if (chatBtn.count() > 0 && (chatBtn.first().textContent().contains("立即沟通"))) {
                foundChatBtn = true;
                break;
            }
            PlaywrightUtil.sleep(1);
        }
        if (!foundChatBtn) {
            validatePage(detailPage, BossPageState.Stage.JOB_DETAIL, "检查立即沟通入口");
            log.warn("未找到立即沟通按钮，跳过岗位: {}", job.getJobName());
            // 关闭详情页
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            return false;
        }
        chatBtn.first().click();
        tuckBrowserAway();
        PlaywrightUtil.sleep(1);
        validatePage(detailPage, BossPageState.Stage.GENERIC_BOSS, "点击立即沟通后");
        log.info("已点击立即沟通，开始等待聊天输入框 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());

        // 4. 等待聊天输入框
        Locator inputLocator = detailPage.locator("div#chat-input.chat-input[contenteditable='true'], textarea.input-area");
        boolean inputReady = false;
        for (int i = 0; i < 20; i++) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                log.info("停止指令已触发，结束等待聊天输入框 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                try { detailPage.close(); } catch (Exception ignore) {}
                return false;
            }
            if (i == 2 || i == 6 || i == 12) {
                // 点击后可能进入网络错误页或安全验证页，提前检查，不必机械等满 20 秒。
                validatePage(detailPage, BossPageState.Stage.GENERIC_BOSS, "等待聊天输入框");
            }
            if (inputLocator.count() > 0 && inputLocator.first().isVisible()) {
                inputReady = true;
                break;
            }
            PlaywrightUtil.sleep(1);
        }
        if (!inputReady) {
            // 明确故障页仍然终止整轮；只是聊天框暂时未出现时保持原行为，
            // 跳过当前岗位，不能把慢加载或单个岗位异常扩大成整轮停止。
            validatePage(detailPage, BossPageState.Stage.GENERIC_BOSS, "等待聊天输入框结束");
            log.warn("聊天输入框等待超时，跳过当前岗位: {}", job.getJobName());
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            return false;
        }
        validatePage(detailPage, BossPageState.Stage.CHAT, "聊天输入框已出现");
        log.info("聊天输入框已出现 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());

        // 5. AI智能生成打招呼语
        String aiMessage = null;
        boolean aiJudgedMismatch = false;
        String aiDeferredError = "";
        String aiAuditJson = "{}";
        String greetingSource = "default";
        if (config.getEnableAI()) {
            String jd = job.getJobInfo();
            if (jd != null && !jd.isEmpty()) {
                AiGreetingResult aiResult = generateAiMessage(keyword, job.getCompanyName(),
                        job.getJobName(), jd);
                aiMessage = aiResult.message();
                aiJudgedMismatch = aiResult.rejected();
                greetingSource = aiResult.source();
                aiDeferredError = aiResult.error();
                aiAuditJson = aiResult.auditJson();
            } else {
                aiDeferredError = "岗位描述为空，AI无法完成要求与简历匹配";
                aiAuditJson = simpleAiAudit("jd", aiDeferredError);
            }
        }
        String auditEncryptId = extractEncryptId(detailUrl);
        String auditEncryptUserId = auditEncryptId != null
                ? encryptIdToUserId.get(auditEncryptId) : null;
        if (aiJudgedMismatch) {
            log.info("AI判定不匹配，跳过（不计入成功）| 公司：{} | 岗位：{}",
                    job.getCompanyName(), job.getJobName());
            try {
                if (auditEncryptId != null) {
                    bossService.updateAiAudit(auditEncryptId, auditEncryptUserId, aiAuditJson);
                }
            } catch (Exception e) {
                log.warn("保存AI审计失败：{}", e.getMessage());
            }
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            return false;
        }
        if (config.getEnableAI() && !isValidString(aiMessage)) {
            String detail = "待处理：" + (isValidString(aiDeferredError)
                    ? aiDeferredError : "AI未生成通过证据校验的招呼语");
            log.warn("{} | 公司：{} | 岗位：{}", detail,
                    job.getCompanyName(), job.getJobName());
            if (auditEncryptId != null) {
                try {
                    bossService.updateAiAudit(auditEncryptId, auditEncryptUserId, aiAuditJson);
                    bossService.updateDeliveryStatus(auditEncryptId, auditEncryptUserId, detail);
                } catch (Exception e) {
                    log.warn("保存AI待处理状态失败：{}", e.getMessage());
                }
            }
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            return false;
        }
        String message = isValidString(aiMessage) ? aiMessage : config.getSayHi();
        if (auditEncryptId != null) {
            try {
                bossService.updateAiAudit(auditEncryptId, auditEncryptUserId, aiAuditJson);
                bossService.updateGreeting(auditEncryptId, auditEncryptUserId, message, greetingSource);
            } catch (Exception e) {
                log.warn("保存最终招呼语失败：{}", e.getMessage());
            }
        }

        // 6. 输入打招呼语
        Locator input = inputLocator.first();
        log.info("开始输入招呼语：准备点击聊天输入框");
        input.click();
        tuckBrowserAway();
        log.info("聊天输入框已点击，开始写入招呼语");
        Object tagObj = input.evaluate("el => el.tagName.toLowerCase()", null,
                new Locator.EvaluateOptions().setTimeout(5_000));
        if (tagObj instanceof String && ((String) tagObj).equals("textarea")) {
            input.fill(message);
        } else {
            // 对 contenteditable 节点写入文本并派发 input 事件
            input.evaluate(
                    "(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input')); }",
                    message, new Locator.EvaluateOptions().setTimeout(5_000));
        }
        log.info("招呼语写入完成，准备查找发送按钮");

        // 7. 点击发送按钮（div.send-message 或 button.btn-send）
        Locator sendText = detailPage.locator("div.send-message, button[type='send'].btn-send, button.btn-send");
        boolean sendSuccess = false;
        String chatBefore = readChatText(detailPage);
        int chatCountBefore = countChatMessages(detailPage);
        if (sendText.count() > 0) {
            log.info("已找到发送按钮，准备点击");
            sendText.first().click();
            tuckBrowserAway();
            PlaywrightUtil.sleep(1);
            log.info("已点击发送，等待聊天记录确认");
            sendSuccess = waitForGreetingConfirmation(
                    detailPage, chatBefore, chatCountBefore, message);
            if (!sendSuccess) {
                String unknown = "结果未知：点击发送后未确认聊天记录出现本次招呼语";
                log.warn("{} | 公司：{} | 岗位：{}",
                        unknown, job.getCompanyName(), job.getJobName());
                if (auditEncryptId != null) {
                    try {
                        bossService.updateDeliveryStatus(auditEncryptId,
                                auditEncryptUserId, unknown);
                    } catch (Exception e) {
                        log.warn("保存发送结果未知状态失败：{}", e.getMessage());
                    }
                }
                try {
                    detailPage.close();
                } catch (Exception ignore) {
                }
                return false;
            }
            // 发送后弹窗可能已自动关；关不掉也不影响投递结果（后面会关详情页）
            try {
                Locator closeBtn = detailPage.locator("div.dialog-container i.icon-close, i.icon-close");
                if (closeBtn.count() > 0 && closeBtn.first().isVisible()) {
                    closeBtn.first().click(new Locator.ClickOptions().setTimeout(3_000));
                }
            } catch (Exception e) {
                log.debug("发送后关闭弹窗跳过：{}", e.getMessage());
            }
        } else {
            validatePage(detailPage, BossPageState.Stage.CHAT, "检查发送按钮");
            log.warn("未找到发送按钮，自动跳过！岗位：{}", job.getJobName());
            if (auditEncryptId != null) {
                try {
                    bossService.updateDeliveryStatus(auditEncryptId, auditEncryptUserId,
                            "投递失败：未找到发送按钮");
                } catch (Exception ignore) {
                }
            }
        }
        if (!sendSuccess) {
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            return false;
        }

        // 8. 发送图片简历（可选）
        boolean imgResume = false;
        if (Boolean.TRUE.equals(config.getSendImgResume())) {
            imgResume = sendImageResume(detailPage);
        }

        log.info("投递完成 | 公司：{} | 岗位：{} | 薪资：{} | 招呼语：{} | 图片简历：{} | 发送成功：{}",
                job.getCompanyName(), job.getJobName(), job.getSalary(), message,
                imgResume ? "已发送" : "未发送", sendSuccess);

        // 9. 关闭新打开的详情页
        try {
            detailPage.close();
        } catch (Exception ignore) {
        }
        PlaywrightUtil.sleep(1);

        // 10. 更新数据库投递状态 & 成功投递加入结果
        if (sendSuccess) {
            // 从详情链接提取 encrypt_id，并映射到 encrypt_user_id
            String encryptId = extractEncryptId(detailUrl);
            String encryptUserId = encryptId != null ? encryptIdToUserId.get(encryptId) : null;
            if (encryptId != null && encryptUserId != null) {
                try {
        bossService.updateDeliveryStatus(encryptId, encryptUserId, "已投递");
                    log.info("投递成功 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}", job.getCompanyName(), job.getJobName(), encryptId, encryptUserId);
                } catch (Exception e) {
                    log.warn("更新投递状态为已投递失败：{}", e.getMessage());
                }
            } else {
                log.debug("未能找到 encryptId/encryptUserId 用于更新投递状态，detailUrl: {}", detailUrl);
            }
            resultList.add(job);
            return true;
        } else {
            // 若发生发送失败，也进行状态更新
            String encryptId = extractEncryptId(detailUrl);
            String encryptUserId = encryptId != null ? encryptIdToUserId.get(encryptId) : null;
            if (encryptId != null && encryptUserId != null) {
                try {
        bossService.updateDeliveryStatus(encryptId, encryptUserId, "投递失败");
                    log.warn("投递失败 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}", job.getCompanyName(), job.getJobName(), encryptId, encryptUserId);
                } catch (Exception e) {
                    log.warn("更新投递状态为投递失败异常：{}", e.getMessage());
                }
            }
            return false;
        }
    }

    

    /** 点卡片等详情接口的超时（毫秒）。默认 30s/90s 太长，失败会把整轮拖死。 */
    private static final double DETAIL_RESPONSE_TIMEOUT_MS = 12_000;

    /**
     * 点击列表卡片并等待 job/detail.json；失败重试一次。
     */
    private Response clickCardForDetail(Locator cards, int index, int totalCount) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                log.info("开始点开第 {}/{} 张卡片获取详情（attempt {}）", index + 1, totalCount, attempt);
                Locator target;
                if (index == 0 && totalCount > 1 && attempt == 1) {
                    // 第一个卡片默认展开可能不发请求：先点第二个再点回第一个
                    cards.nth(1).click(new Locator.ClickOptions().setTimeout(5_000));
                    PlaywrightUtil.sleep(1);
                    target = cards.nth(0);
                } else {
                    target = cards.nth(index);
                }
                final Locator cardToClick = target;
                Response resp = page.waitForResponse(
                        r -> {
                            try {
                                String url = r.url();
                                return url != null
                                        && url.contains("/wapi/zpgeek/job/detail.json")
                                        && "GET".equalsIgnoreCase(r.request().method());
                            } catch (Throwable ignore) {
                                return false;
                            }
                        },
                        new Page.WaitForResponseOptions().setTimeout(
                                attempt == 1 ? DETAIL_RESPONSE_TIMEOUT_MS : 20_000),
                        () -> cardToClick.click(new Locator.ClickOptions().setTimeout(5_000)));
                if (resp != null) {
                    log.info("详情接口已返回（attempt {}），继续处理第 {} 张卡片", attempt, index + 1);
                    return resp;
                }
            } catch (Throwable e) {
                throwIfBrowserSessionClosed(e, "点击岗位卡片");
                log.warn("拉取岗位详情失败（第{}次）：{}", attempt, e.getMessage());
                PlaywrightUtil.sleep(1);
            }
        }
        log.warn("第 {}/{} 张卡片详情接口两次均未返回，按详情缺失处理", index + 1, totalCount);
        // 接口偶发失败可以只跳过当前岗位；但必须先证明主列表页仍在正常工作。
        // 若页面已经空白、断网或跳到验证页，不能把整轮故障伪装成“详情缺失”。
        validateCurrentPage(BossPageState.Stage.JOB_LIST, "详情接口失败后检查岗位列表");
        return null;
    }

    /** 从右侧详情面板读取 HR 活跃文案 */
    private String readBossActiveFromDom() {
        try {
            Locator node = page.locator("span.boss-active-time").first();
            if (node.count() == 0 || !node.isVisible()) {
                return null;
            }
            String text = node.textContent();
            if (text == null || text.isBlank()) {
                return null;
            }
            String trimmed = text.trim();
            String matched = matchActivePhrase(trimmed);
            return matched != null ? matched : trimmed;
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取HR活跃状态");
            return null;
        }
    }

    /** 接口响应丢失时，从右侧详情面板读取职位描述，避免把已加载岗位误判为失败。 */
    private String readJobDescriptionFromDom() {
        try {
            Locator description = page.locator(JOB_DESCRIPTION);
            if (description.count() == 0) return null;
            String text = description.first().textContent();
            return text == null ? null : text.trim();
        } catch (Exception ignored) {
            throwIfBrowserSessionClosed(ignored, "读取岗位描述");
            return null;
        }
    }

    private String readChatText(Page targetPage) {
        String[] selectors = {
                ".dialog-con", ".chat-content", ".chat-record", ".message-list"
        };
        for (String selector : selectors) {
            try {
                Locator locator = targetPage.locator(selector);
                if (locator.count() == 0 || !locator.first().isVisible()) continue;
                String text = locator.first().innerText();
                if (text != null && !text.isBlank()) return text;
            } catch (Exception ignored) {
                throwIfBrowserSessionClosed(ignored, "读取聊天记录");
            }
        }
        return "";
    }

    private int countChatMessages(Page targetPage) {
        try {
            return targetPage.locator(".dialog-con .message-item, "
                    + ".dialog-con .chat-message, .dialog-con [class*='message-card'], "
                    + ".dialog-con [class*='item-myself'], "
                    + ".dialog-con [class*='message-item']").count();
        } catch (Exception ignored) {
            throwIfBrowserSessionClosed(ignored, "统计聊天消息");
            return 0;
        }
    }

    private boolean waitForGreetingConfirmation(Page targetPage, String beforeText,
                                                int beforeCount, String greeting) {
        for (int i = 0; i < 20; i++) {
            if (i == 0 || i % 5 == 0) {
                validatePage(targetPage, BossPageState.Stage.CHAT, "确认招呼语发送结果");
            }
            String afterText = readChatText(targetPage);
            int afterCount = countChatMessages(targetPage);
            if (confirmsGreetingSent(beforeText, beforeCount,
                    afterText, afterCount, greeting)) {
                log.info("已确认聊天记录出现本次招呼语");
                return true;
            }
            if (isStopRequested() || riskStopped) return false;
            PlaywrightUtil.sleep(1);
        }
        return false;
    }

    static boolean confirmsGreetingSent(String beforeText, int beforeCount,
                                        String afterText, int afterCount, String greeting) {
        String expected = normalizeChatText(greeting);
        String after = normalizeChatText(afterText);
        String before = normalizeChatText(beforeText);
        if (expected.isBlank() || after.isBlank()) return false;
        boolean changed = !after.equals(before) || afterCount > beforeCount;
        if (!changed) return false;
        if (countOccurrences(after, expected) > countOccurrences(before, expected)) {
            return true;
        }
        int fragmentLength = Math.min(18, expected.length());
        String fragment = expected.substring(0, fragmentLength);
        return fragmentLength >= 8
                && countOccurrences(after, fragment) > countOccurrences(before, fragment);
    }

    private static String normalizeChatText(String value) {
        return nullToEmpty(value).replaceAll("[\\s\\u00A0]+", "");
    }

    private static int countOccurrences(String text, String fragment) {
        if (text == null || fragment == null || fragment.isBlank()) return 0;
        int count = 0;
        int from = 0;
        while (true) {
            int index = text.indexOf(fragment, from);
            if (index < 0) return count;
            count++;
            from = index + fragment.length();
        }
    }

    /**
     * 注册列表响应监听：缓存 joblist 里的 HR 活跃字段，供点卡前初筛。
     */
    private void attachJobListResponseListener() {
        if (page == null || jobListListenerAttached) {
            return;
        }
        jobListListenerAttached = true;
        page.onResponse(resp -> {
            try {
                String url = resp.url();
                if (url == null) {
                    return;
                }
                boolean listApi = url.contains("/wapi/zpgeek/search/joblist.json")
                        || url.contains("/wapi/zpgeek/pc/recommend/job/list.json")
                        || url.contains("/wapi/zpgeek/job/list.json");
                if (!listApi || !"GET".equalsIgnoreCase(resp.request().method())) {
                    return;
                }
                if (resp.status() != 200) {
                    return;
                }
                String body = resp.text();
                if (body == null || body.isBlank()) {
                    return;
                }
                ingestJobListJson(body);
            } catch (Throwable e) {
                log.debug("监听岗位列表响应处理异常：{}", e.getMessage());
            }
        });
    }

    private void ingestJobListJson(String body) {
        org.json.JSONObject root = new org.json.JSONObject(body);
        org.json.JSONObject zpData = root.optJSONObject("zpData");
        if (zpData == null) {
            return;
        }
        org.json.JSONArray jobList = zpData.optJSONArray("jobList");
        if (jobList == null) {
            jobList = zpData.optJSONArray("list");
        }
        if (jobList == null) {
            return;
        }
        int cached = 0;
        for (int i = 0; i < jobList.length(); i++) {
            org.json.JSONObject item = jobList.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String jobId = firstNonBlank(
                    item.optString("encryptJobId", null),
                    item.optString("encryptId", null),
                    item.optString("jobId", null));
            if (jobId == null || jobId.isBlank()) {
                continue;
            }
            String salary = firstNonBlank(item.optString("salaryDesc", null),
                    item.optString("salaryText", null), item.optString("salary", null));
            if (salary != null) {
                listSalaryByJobId.put(jobId, BossSalaryText.normalize(salary));
            }
            String active = firstNonBlank(
                    item.optString("activeTimeDesc", null),
                    item.optString("bossActiveTimeDesc", null),
                    item.optString("hrActiveTimeDesc", null),
                    item.optString("bossActiveDesc", null));
            // 部分版本活跃文案挂在嵌套对象上
            if (active == null || active.isBlank()) {
                org.json.JSONObject bossInfo = item.optJSONObject("bossInfo");
                if (bossInfo != null) {
                    active = firstNonBlank(
                            bossInfo.optString("activeTimeDesc", null),
                            bossInfo.optString("activeDesc", null));
                }
            }
            if (active != null && !active.isBlank()) {
                listHrActiveByJobId.put(jobId, active.trim());
                cached++;
            }
        }
        if (cached > 0) {
            log.debug("列表接口缓存 HR 活跃文案 {} 条，累计 {}", cached, listHrActiveByJobId.size());
        }
    }

    private String resolveListSalary(Locator card, String jobId) {
        if (jobId != null) {
            String cached = listSalaryByJobId.get(jobId);
            if (cached != null && !cached.isBlank()) return cached;
        }
        String salary = BossSalaryText.normalize(safeCardText(card, JOB_CARD_SALARY));
        if (!salary.isBlank()) return salary;
        try {
            return BossSalaryText.extract(card.textContent());
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取岗位薪资");
            return "";
        }
    }

    private String resolveListHrActive(Locator card, String jobId) {
        if (jobId != null && !jobId.isBlank()) {
            String cached = listHrActiveByJobId.get(jobId);
            if (cached != null && !cached.isBlank()) {
                return cached;
            }
        }
        // 卡片 DOM 偶发带活跃文案（详情区/标签）
        String fromDom = safeCardText(card, "span.boss-active-time");
        if (fromDom != null && !fromDom.isBlank()) {
            return fromDom.trim();
        }
        try {
            String raw = card.innerText();
            String matched = matchActivePhrase(raw);
            if (matched != null) {
                return matched;
            }
        } catch (Exception ignore) {
            throwIfBrowserSessionClosed(ignore, "读取HR活跃状态");
        }
        return null;
    }

    private String extractEncryptJobIdFromCard(Locator card) {
        try {
            Locator link = card.locator("a.job-name, a[href*='/job_detail/']").first();
            if (link.count() == 0) {
                return null;
            }
            String href = link.getAttribute("href");
            if (href == null || href.isBlank()) {
                return null;
            }
            return extractEncryptId(href);
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取岗位标识");
            return null;
        }
    }

    /**
     * 从一段文本里抠出 Boss 常见的活跃状态短语。
     */
    private String matchActivePhrase(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String[] phrases = {
                "刚刚活跃", "今日活跃", "3日内活跃", "本周活跃", "2周内活跃", "本月活跃",
                "近半年活跃", "半年前活跃", "在线",
                "2月内活跃", "3月内活跃", "4月内活跃", "5月内活跃"
        };
        for (String p : phrases) {
            if (text.contains(p)) {
                return p;
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    /**
     * 注册页面响应监听：拦截 /wapi/zpgeek/job/detail.json 请求并解析写库
     */
    private void attachJobDetailResponseListener() {
        if (page == null) return;
        page.onResponse(resp -> {
            try {
                String url = resp.url();
                if (url == null) return;
                // 仅处理 Boss 岗位详情接口（GET）
                if (url.contains("/wapi/zpgeek/job/detail.json") &&
                        "GET".equalsIgnoreCase(resp.request().method())) {
                    String body = null;
                    try {
                        body = resp.text();
                    } catch (Throwable ignore) {
                        // 某些情况下可能拿不到文本，忽略
                    }
                    if (body == null || body.isEmpty()) return;

                    // 保存原始 JSON 到 target/job.txt
                    appendRawJson(body);

                    // 仅记录映射与原始 JSON；入库逻辑已移动到点击卡片时
                    JSONObject root = new JSONObject(body);
                    JSONObject zpData = root.optJSONObject("zpData");
                    if (zpData == null) return;
                    JSONObject jobInfo = zpData.optJSONObject("jobInfo");
                    if (jobInfo == null) return;
                    String encryptId = jobInfo.optString("encryptId", null);
                    String encryptUserId = jobInfo.optString("encryptUserId", null);
                    if (encryptId != null && encryptUserId != null) {
                        encryptIdToUserId.put(encryptId, encryptUserId);
                    }
                }
            } catch (Throwable e) {
                log.debug("监听岗位详情响应处理异常：{}", e.getMessage());
            }
        });
    }


    /**
     * 追加保存原始 JSON 到 target/job.txt
     */
    private void appendRawJson(String body) {
        try {
            java.io.File dir = new java.io.File("target");
            if (!dir.exists()) dir.mkdirs();
            java.io.File file = new java.io.File(dir, "job.txt");
            try (java.io.FileWriter fw = new java.io.FileWriter(file, true)) {
                fw.write(body);
                fw.write(System.lineSeparator());
                fw.write("\n");
            }
        } catch (Exception e) {
            log.debug("写入 target/job.txt 失败：{}", e.getMessage());
        }
    }

    /**
     * 从详情页 URL 中提取 encrypt_id
     */
    private String extractEncryptId(String detailUrl) {
        try {
            if (detailUrl == null) return null;
            String key = "/job_detail/";
            int idx = detailUrl.indexOf(key);
            if (idx < 0) return null;
            int start = idx + key.length();
            int end = detailUrl.indexOf(".html", start);
            if (end < 0) end = detailUrl.length();
            return detailUrl.substring(start, end);
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取岗位卡片");
            return null;
        }
    }

    public boolean isValidString(String str) {
        return str != null && !str.isEmpty();
    }

    private boolean sendImageResume(Page page) {
        try {
            // 0) 资源存在性校验，避免后续无效操作
            URL resourceUrlCheck = Boss.class.getResource("/resume.jpg");
            if (resourceUrlCheck == null) {
                log.error("资源文件 resume.jpg 不存在，跳过发送图片简历");
                return false;
            }

            // 进入聊天页
            if (!page.url().contains("/web/geek/chat")) {
                Locator chatBtn = page.locator("a.btn-startchat, a.op-btn-chat");
                if (chatBtn.count() == 0) {
                    log.warn("未找到【继续沟通/立即沟通】按钮，跳过发送图片简历");
                    return false;
                }
                chatBtn.first().click();
                page.waitForURL("**/web/geek/chat**", new Page.WaitForURLOptions().setTimeout(15_000));
            }

            // 1) 解析图片路径（在可能触发文件选择器前就准备好）
            java.nio.file.Path imagePath = resolveResumeImage();

            // 精准定位聊天工具栏内的图片输入，避免匹配到页面其他上传控件
            Locator imgContainer = page.locator("div.btn-sendimg[aria-label='发送图片'], div[aria-label='发送图片'].btn-sendimg");
            Locator imageInput = imgContainer.locator("input[type='file'][accept*='image']").first();
            if (imageInput.count() == 0) {
                // 若未渲染，尝试拦截系统文件选择器；若未出现则普通点击促使 input 出现
                if (imgContainer.count() > 0) {
                    boolean chooserHandled = false;
                    try {
                        com.microsoft.playwright.FileChooser chooser = page.waitForFileChooser(() -> {
                            imgContainer.first().click();
                        });
                        chooser.setFiles(imagePath);
                        chooserHandled = true;
                        log.info("通过 FileChooser 直接提交图片文件，避免系统窗口阻塞");
                    } catch (com.microsoft.playwright.PlaywrightException ignore) {
                        // 未弹出系统文件选择器，继续常规流程
                    }
                    if (!chooserHandled) {
                        PlaywrightUtil.sleep(1);
                        imageInput = imgContainer.locator("input[type='file'][accept*='image']").first();
                    }
                }
            }
            imageInput.waitFor(new Locator.WaitForOptions().setTimeout(10_000));

            // 上传图片
            imageInput.setInputFiles(imagePath);
            PlaywrightUtil.sleep(1);
            return true;
        } catch (Throwable e) {
            throwIfBrowserSessionClosed(e, "发送图片简历");
            log.error("发送图片简历失败：{}", e.getMessage(), e);
            return false;
        }
    }

    private java.nio.file.Path resolveResumeImage() throws Exception {
        URL resourceUrl = Boss.class.getResource("/resume.jpg");
        if (resourceUrl == null) {
            throw new IllegalStateException("资源文件 /resume.jpg 未找到，请将图片放置到 src/main/resources 目录下");
        }
        if ("file".equalsIgnoreCase(resourceUrl.getProtocol())) {
            return java.nio.file.Paths.get(resourceUrl.toURI());
        }
        java.nio.file.Path temp = java.nio.file.Files.createTempFile("resume-", ".jpg");
        try (java.io.InputStream in = Boss.class.getResourceAsStream("/resume.jpg")) {
            if (in == null) {
                throw new IllegalStateException("无法从类路径读取 /resume.jpg 资源");
            }
            java.nio.file.Files.copy(in, temp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return temp;
    }

    /** 期望月薪默认下限（K），约 8000 元 */
    private static final int DEFAULT_EXPECTED_SALARY_MIN_K = 8;
    /** 期望月薪默认上限（K），约 20000 元 */
    private static final int DEFAULT_EXPECTED_SALARY_MAX_K = 20;

    /**
     * 硬匹配：岗位薪资区间与期望月薪（默认 8～20K）是否有交集。
     *
     * @return true = 不符合，应跳过；false = 符合
     */
    private boolean isListSalaryOutsideExpected(String salary) {
        // 列表缺失或未能解析时继续读详情，最终投递仍必须通过薪资校验。
        return parseJobSalaryToMonthlyK(salary) != null && isSalaryNotExpected(salary);
    }

    private boolean isSalaryNotExpected(String salary) {
        try {
            int[] expect = resolveExpectedSalaryK();
            int miniK = expect[0];
            int maxK = expect[1];
            if (salary == null || salary.isBlank()) {
                return true;
            }
            String text = salary.trim();
            if (text.contains("面议") || text.contains("薪资面议") || text.equalsIgnoreCase("negotiable")) {
                return true;
            }

            double[] jobK = parseJobSalaryToMonthlyK(text);
            if (jobK == null) {
                return true;
            }
            double jobMin = jobK[0];
            double jobMax = jobK[1];
            double midpoint = (jobMin + jobMax) / 2.0;
            // 低薪区间贴着期望下限不算合适，按区间中位数判断。
            if (midpoint < miniK - 0.05) {
                return true;
            }
            return jobMin > maxK + 0.05;
        } catch (Exception e) {
            log.error("岗位薪资获取异常！薪资文本【{}】,异常信息【{}】", salary, e.getMessage(), e);
            return true;
        }
    }

    /** 返回 [minK, maxK]，库未配置时用 8～20 */
    private int[] resolveExpectedSalaryK() {
        List<Integer> expected = config == null ? null : config.getExpectedSalary();
        int min = DEFAULT_EXPECTED_SALARY_MIN_K;
        int max = DEFAULT_EXPECTED_SALARY_MAX_K;
        if (expected != null && !expected.isEmpty()) {
            Integer cfgMin = expected.get(0);
            if (cfgMin != null && cfgMin > 0) {
                min = cfgMin;
            }
            if (expected.size() > 1) {
                Integer cfgMax = expected.get(1);
                if (cfgMax != null && cfgMax > 0) {
                    max = cfgMax;
                }
            }
        }
        if (max < min) {
            max = min;
        }
        return new int[]{min, max};
    }

    private Integer getMinimumSalary(List<Integer> expectedSalary) {
        return resolveExpectedSalaryK()[0];
    }

    private Integer getMaximumSalary(List<Integer> expectedSalary) {
        return resolveExpectedSalaryK()[1];
    }

    /**
     * 把 Boss 薪资文案解析成月薪 K 区间。
     * 支持：8-15K、10K、8000-20000、1.5-2万、150-220元/天。
     */
    private double[] parseJobSalaryToMonthlyK(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = BossSalaryText.normalize(raw).replace("·", " ")
                .replace("•", " ").replaceAll("\\d+薪", " ").trim();
        if (text.contains("面议") || text.equalsIgnoreCase("negotiable")) return null;
        String amount = BossSalaryText.extract(text);
        if (!amount.isBlank()) {
            text = amount;
        } else if (!text.matches("\\d+(?:\\.\\d+)?(?:\\s*[-~～—–－到至]\\s*\\d+(?:\\.\\d+)?)?")) {
            return null;
        }
        boolean dayRate = text.contains("/天") || text.contains("/日");
        boolean wan = text.contains("万") || text.contains("萬");
        boolean hasK = text.toLowerCase(Locale.ROOT).contains("k");
        text = text.replaceAll("(?i)(\\d+(?:\\.\\d+)?)\\s*[k万萬]\\s*([-~～—–－到至])", "$1$2");

        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d+(?:\\.\\d+)?)\\s*[-~～—–－到至]\\s*(\\d+(?:\\.\\d+)?)")
                .matcher(text);
        double a;
        double b;
        if (m.find()) {
            a = Double.parseDouble(m.group(1));
            b = Double.parseDouble(m.group(2));
        } else {
            java.util.regex.Matcher single = java.util.regex.Pattern
                    .compile("(\\d+(?:\\.\\d+)?)")
                    .matcher(text);
            if (!single.find()) {
                return null;
            }
            a = Double.parseDouble(single.group(1));
            b = a;
        }
        if (b < a) {
            double t = a;
            a = b;
            b = t;
        }

        if (dayRate) {
            // 元/天 → 月薪 K：日薪 * 21.75 / 1000
            a = a * 21.75 / 1000.0;
            b = b * 21.75 / 1000.0;
            return new double[]{a, b};
        }
        if (wan) {
            a *= 10.0; // 1.5万 = 15K
            b *= 10.0;
            return new double[]{a, b};
        }
        if (hasK) {
            return new double[]{a, b};
        }
        // 无单位：大于 100 按「元」处理，否则按 K
        if (a >= 100 || b >= 100) {
            return new double[]{a / 1000.0, b / 1000.0};
        }
        return new double[]{a, b};
    }

    /**
     * HR 活跃是否允许投递。
     * <ul>
     *   <li>白名单（deadStatus）非空：活跃描述需包含其中任一关键词</li>
     *   <li>白名单为空且旧开关 filterDeadHR=true：沿用「含年则过滤」</li>
     *   <li>其余：不限制</li>
     * </ul>
     */
    private boolean isHrActiveAllowed(String activeTimeText) {
        List<String> allowList = config != null ? config.getDeadStatus() : null;
        if (allowList != null && !allowList.isEmpty()) {
            if (activeTimeText == null || activeTimeText.isBlank()) {
                return false;
            }
            for (String keyword : allowList) {
                if (keyword != null && !keyword.isBlank() && activeTimeText.contains(keyword.trim())) {
                    return true;
                }
            }
            return false;
        }
        if (Boolean.TRUE.equals(config != null ? config.getFilterDeadHR() : null)) {
            return activeTimeText == null || !activeTimeText.contains("年");
        }
        return true;
    }

    public boolean containsDeadStatus(String activeTimeText, List<String> deadStatus) {
        for (String status : deadStatus) {
            if (activeTimeText.contains(status)) {
                return true;// 一旦找到包含的值，立即返回 true
            }
        }
        return false;// 如果没有找到，返回 false
    }

    /** AI 调用最多重试次数；主通道 90s + 备用 90s，无限重试会把 Playwright 单线程卡死几十分钟 */
    private static final int AI_MAX_ATTEMPTS = 3;

    private static final int MIN_GREETING_LENGTH = 30;
    private static final int MAX_GREETING_LENGTH = 160;
    private static final int COMPACT_GREETING_MAX = 140;
    private static final int PREFERRED_GREETING_MIN = 45;
    private static final int PREFERRED_GREETING_MAX = 70;

    /** Isolated text-only preview. Null browser/store dependencies are intentional fail-closed guards. */
    public static Map<String, Object> previewOnly(AiService ai, String reference, String keyword, String company,
                                                  String title, String jd) {
        Boss preview = new Boss(null, ai, null, null);
        BossConfig config = new BossConfig();
        config.setSayHi(reference);
        preview.setConfig(config);
        AiGreetingResult result = preview.generateAiMessage(keyword, company, title, jd);
        Map<String, Object> output = new java.util.LinkedHashMap<>();
        output.put("qualityOk", result.message() != null && !result.message().isBlank() && !result.rejected());
        output.put("greeting", nullToEmpty(result.message()));
        output.put("validation", result.rejected() ? "岗位不匹配" : nullToEmpty(result.error()));
        output.put("diagnostic", result.auditJson());
        return output;
    }

    private AiGreetingResult generateAiMessage(String keyword, String company,
                                               String jobName, String jd) {
        lastAiAuditJson = simpleAiAudit("start", "");
        if (isAiTemporarilyUnavailable()) {
            lastAiAuditJson = simpleAiAudit("availability", "AI暂时不可用");
            return AiGreetingResult.deferred("AI暂时不可用", lastAiAuditJson);
        }
        AiEntity aiConfig = aiService.getAiConfig();
        String introduce = (aiConfig != null && aiConfig.getIntroduce() != null) ? aiConfig.getIntroduce() : "";
        String prompt = (aiConfig != null) ? aiConfig.getPrompt() : null;
        String matchPrompt = buildMatchPrompt(prompt, introduce, keyword, jobName, jd);
        AiMatchResult match = requestMatchAnalysis(matchPrompt, jobName);
        if (!match.completed()) {
            markAiUnavailableFor(AI_RETRY_EXHAUSTED_PAUSE_MS);
            log.warn("AI岗位分析重试耗尽，岗位转为待处理：{}", jobName);
            lastAiAuditJson = simpleAiAudit("match", "AI岗位分析重试耗尽");
            return AiGreetingResult.deferred("AI岗位分析重试耗尽", lastAiAuditJson);
        }
        if (!match.matched()) {
            log.info("AI判定岗位不匹配，跳过打招呼：{} | {}", jobName, match.reason());
            lastAiAuditJson = matchAudit(match);
            return AiGreetingResult.mismatch(lastAiAuditJson);
        }
        List<MatchedPoint> verified = new ArrayList<>();
        for (MatchedPoint point : match.points()) {
            if (point != null
                    && isVerbatimFragment(introduce, point.evidence(), 3)
                    && isVerbatimFragment(jd, point.requirement(), 2)) {
                verified.add(point);
            }
        }
        if (verified.isEmpty()) {
            log.warn("AI提取的岗位要求或简历证据无法在原文中定位：{}", jobName);
            lastAiAuditJson = simpleAiAudit("match-grounding",
                    "AI提取的岗位要求或简历证据无法在原文中定位");
            return AiGreetingResult.deferred(
                    "AI提取的岗位要求或简历证据无法在原文中定位", lastAiAuditJson);
        }
        List<MatchedPoint> selectedPoints = selectGreetingPoints(verified);
        String greetingPrompt = buildGreetingPrompt(company, jobName, jd,
                selectedPoints, recentGreetingOpenings, config.getSayHi());
        String generated = requestGreeting(greetingPrompt, jobName, selectedPoints);
        if (isValidString(generated)) {
            recordGreetingUsage(generated, selectedPoints);
            return AiGreetingResult.message(generated, "ai", lastAiAuditJson);
        }
        log.warn("AI招呼语未通过证据与质量校验，岗位转为待处理：{}", jobName);
        if (!isValidString(lastAiAuditJson)) lastAiAuditJson =
                simpleAiAudit("greeting", "AI招呼语未通过证据与质量校验");
        return AiGreetingResult.deferred("AI招呼语未通过证据与质量校验", lastAiAuditJson);
    }

    private AiMatchResult requestMatchAnalysis(String prompt, String jobName) {
        int waitSeconds = 3;
        for (int attempt = 1; attempt <= AI_MAX_ATTEMPTS; attempt++) {
            if (stoppedByUser()) return AiMatchResult.unavailable();
            try {
                String raw = aiService.sendRequest(prompt, 700);
                AiMatchResult parsed = parseMatchResult(raw);
                if (parsed != null) return parsed;
                log.warn("AI岗位分析格式无效，{}秒后重试（第{}/{}次）：{}",
                        waitSeconds, attempt, AI_MAX_ATTEMPTS, jobName);
            } catch (Exception error) {
                if (!AiRequestException.isRetryable(error)) {
                    markAiUnavailable(error);
                    log.warn("AI岗位分析不可用：{} | {}", jobName, error.getMessage());
                    return AiMatchResult.unavailable();
                }
                log.warn("AI岗位分析失败，{}秒后重试（第{}/{}次）：{} | {}",
                        waitSeconds, attempt, AI_MAX_ATTEMPTS, jobName, error.getMessage());
            }
            if (attempt < AI_MAX_ATTEMPTS) {
                PlaywrightUtil.sleep(waitSeconds);
                waitSeconds = Math.min(10, waitSeconds + 2);
            }
        }
        return AiMatchResult.unavailable();
    }

    private String requestGreeting(String prompt, String jobName,
                                   String requirement, String evidence) {
        return requestGreeting(prompt, jobName,
                List.of(new MatchedPoint(requirement, evidence, "high")));
    }

    private String requestGreeting(String prompt, String jobName,
                                   List<MatchedPoint> points) {
        int waitSeconds = 3;
        // 严格校验最多 3 次；全部失败后复用已收到的模型输出做一次宽松兜底，不额外发请求。
        List<String> rawResponses = new ArrayList<>(AI_MAX_ATTEMPTS);
        lastAiAuditJson = greetingAuditJson(rawResponses, null, null, "");
        for (int attempt = 1; attempt <= AI_MAX_ATTEMPTS; attempt++) {
            if (stoppedByUser()) {
                lastAiAuditJson = greetingAuditJson(rawResponses, null, null, "用户停止");
                return null;
            }
            try {
                String raw = aiService.sendRequest(prompt, 480);
                rawResponses.add(raw);
                GreetingValidationResult validation =
                        parseGroundedGreeting(raw, points, false);
                if (validation.accepted()) {
                    if (isRecentOpeningRepeated(validation.greeting()) && attempt < 2) {
                        log.warn("招呼语开头近期重复，使用相同材料重写一次：{}", jobName);
                        continue;
                    }
                    lastAiAuditJson = greetingAuditJson(
                            rawResponses, validation, null, "");
                    return validation.greeting();
                }
                logGreetingValidationFailure(jobName, attempt, waitSeconds, raw, validation);
                GreetingValidationResult lenient =
                        parseGroundedGreeting(raw, points, true);
                if (lenient.accepted()) {
                    if (isRecentOpeningRepeated(lenient.greeting()) && attempt < 2) {
                        log.warn("招呼语开头近期重复，使用相同材料重写一次：{}", jobName);
                        continue;
                    }
                    log.warn("AI招呼语严格校验未通过，宽松复核采用：{} | len={} | "
                                    + "strictReason={} | lenientReason={}",
                            jobName, lenient.greetingLength(), validation.reason(),
                            lenient.reason());
                    lastAiAuditJson = greetingAuditJson(
                            rawResponses, validation, lenient, "");
                    return lenient.greeting();
                }
                lastAiAuditJson = greetingAuditJson(
                        rawResponses, validation, lenient, "");

                // Compact fallback: if lenient failed but greeting is just too long, trim locally
                if (lenient.greetingLength() > COMPACT_GREETING_MAX) {
                    String rawForCompact = null;
                    for (int ri = rawResponses.size() - 1; ri >= 0; ri--) {
                        String r = rawResponses.get(ri);
                        if (r != null && !r.isBlank()) { rawForCompact = r; break; }
                    }
                    if (rawForCompact != null) {
                        GreetingValidationResult compacted =
                                validateCompactedGreeting(rawForCompact, points, true);
                        if (compacted != null && compacted.accepted()
                                && !isRecentOpeningRepeated(compacted.greeting())) {
                            log.warn("AI招呼语compact兜底采用：{} | len={} | reason={}",
                                    jobName, compacted.greetingLength(), compacted.reason());
                            lastAiAuditJson = greetingAuditJson(
                                    rawResponses, validation, compacted, "");
                            return compacted.greeting();
                        }
                    }
                }
            } catch (Exception error) {
                if (!AiRequestException.isRetryable(error)) {
                    markAiUnavailable(error);
                    log.warn("AI招呼语不可用：{} | {}", jobName, error.getMessage());
                    lastAiAuditJson = greetingAuditJson(rawResponses, null, null,
                            "AI招呼语不可用：" + error.getMessage());
                    return null;
                }
                log.warn("AI招呼语失败，{}秒后重试（第{}/{}次）：{} | {}",
                        waitSeconds, attempt, AI_MAX_ATTEMPTS, jobName, error.getMessage());
            }
            if (attempt < AI_MAX_ATTEMPTS) {
                PlaywrightUtil.sleep(waitSeconds);
                waitSeconds = Math.min(10, waitSeconds + 2);
            }
        }
        if (stoppedByUser()) {
            lastAiAuditJson = greetingAuditJson(rawResponses, null, null, "用户停止");
            return null;
        }
        return null;
    }

    private void logGreetingValidationFailure(String jobName, int attempt, int waitSeconds,
                                               String raw, GreetingValidationResult validation) {
        String retry = attempt < AI_MAX_ATTEMPTS
                ? waitSeconds + "秒后重试" : "即将尝试宽松兜底";
        log.warn("AI招呼语质检未通过，{}（第{}/{}次）：{} | reason={} | len={} | "
                        + "evidenceQuoteInSource={} | evidenceQuoteInGreeting={} | "
                        + "requirementQuoteInJd={} | requirementQuoteInGreeting={} | raw={}",
                retry, attempt, AI_MAX_ATTEMPTS, jobName, validation.reason(),
                validation.greetingLength(), validation.evidenceQuoteInSource(),
                validation.evidenceQuoteInGreeting(), validation.requirementQuoteInJd(),
                validation.requirementQuoteInGreeting(), abbreviateForLog(raw, 700));
    }

    private static String abbreviateForLog(String value, int maxLength) {
        String text = nullToEmpty(value).replace("\r", " ").replace("\n", " ").trim();
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    }

    private List<MatchedPoint> selectGreetingPoints(List<MatchedPoint> verified) {
        List<MatchedPoint> ranked = new ArrayList<>(verified);
        ranked.sort((left, right) -> Integer.compare(
                greetingPointScore(right), greetingPointScore(left)));
        List<MatchedPoint> selected = new ArrayList<>();
        Set<String> evidenceKeys = new HashSet<>();
        for (MatchedPoint point : ranked) {
            String key = normalizeForGrounding(point.evidence());
            if (key.length() > 24) key = key.substring(0, 24);
            if (!evidenceKeys.add(key)) continue;
            selected.add(point);
            if (selected.size() >= 3) break;
        }
        return selected.isEmpty() ? List.of(verified.get(0)) : selected;
    }

    private int greetingPointScore(MatchedPoint point) {
        int score = "high".equalsIgnoreCase(point.strength()) ? 3
                : "medium".equalsIgnoreCase(point.strength()) ? 2 : 1;
        if (point.evidence().matches(".*\\d+(?:\\.\\d+)?\\s*(?:%|条|类|个|节点|次|K|元).*")) {
            score += 2;
        }
        String key = normalizeForGrounding(point.evidence());
        if (key.length() > 24) key = key.substring(0, 24);
        if (!recentEvidenceKeys.contains(key)) score += 2;
        return score;
    }

    private boolean isRecentOpeningRepeated(String greeting) {
        return recentGreetingOpenings.contains(greetingOpeningKey(greeting));
    }

    private void recordGreetingUsage(String greeting, List<MatchedPoint> points) {
        String opening = greetingOpeningKey(greeting);
        if (!opening.isBlank()) {
            recentGreetingOpenings.remove(opening);
            recentGreetingOpenings.addLast(opening);
            while (recentGreetingOpenings.size() > 20) recentGreetingOpenings.removeFirst();
        }
        for (MatchedPoint point : points) {
            String key = normalizeForGrounding(point.evidence());
            if (key.length() > 24) key = key.substring(0, 24);
            if (key.isBlank()) continue;
            recentEvidenceKeys.remove(key);
            recentEvidenceKeys.addLast(key);
            while (recentEvidenceKeys.size() > 30) recentEvidenceKeys.removeFirst();
        }
    }

    private static String greetingOpeningKey(String greeting) {
        String normalized = normalizeForGrounding(greeting);
        return normalized.length() <= 18 ? normalized : normalized.substring(0, 18);
    }

    private static String simpleAiAudit(String stage, String error) {
        try {
            return new JSONObject()
                    .put("stage", nullToEmpty(stage))
                    .put("error", nullToEmpty(error))
                    .toString();
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private static String matchAudit(AiMatchResult match) {
        try {
            JSONArray capabilities = new JSONArray();
            if (match != null && match.points() != null) {
                for (MatchedPoint point : match.points()) {
                    capabilities.put(new JSONObject()
                            .put("requirement", point.requirement())
                            .put("evidence", point.evidence())
                            .put("strength", point.strength()));
                }
            }
            return new JSONObject()
                    .put("stage", "match")
                    .put("matched", match != null && match.matched())
                    .put("requirement", match == null ? "" : nullToEmpty(match.requirement()))
                    .put("evidence", match == null ? "" : nullToEmpty(match.evidence()))
                    .put("reason", match == null ? "" : nullToEmpty(match.reason()))
                    .put("capabilities", capabilities)
                    .toString();
        } catch (Exception ignored) {
            return simpleAiAudit("match", "审计序列化失败");
        }
    }

    private static String greetingAuditJson(List<String> rawResponses,
                                             GreetingValidationResult strict,
                                             GreetingValidationResult lenient,
                                             String error) {
        try {
            JSONArray attempts = new JSONArray();
            if (rawResponses != null) {
                for (String raw : rawResponses) {
                    attempts.put(abbreviateForLog(raw, 1200));
                }
            }
            JSONObject audit = new JSONObject()
                    .put("stage", "greeting")
                    .put("error", nullToEmpty(error))
                    .put("attempts", attempts);
            if (strict != null) audit.put("strict", validationAudit(strict));
            if (lenient != null) audit.put("lenient", validationAudit(lenient));
            return audit.toString();
        } catch (Exception ignored) {
            return simpleAiAudit("greeting", "审计序列化失败");
        }
    }

    private static JSONObject validationAudit(GreetingValidationResult validation)
            throws Exception {
        return new JSONObject()
                .put("accepted", validation.accepted())
                .put("lenient", validation.lenient())
                .put("reason", validation.reason())
                .put("length", validation.greetingLength())
                .put("evidenceQuoteInSource", validation.evidenceQuoteInSource())
                .put("evidenceQuoteInGreeting", validation.evidenceQuoteInGreeting())
                .put("requirementQuoteInJd", validation.requirementQuoteInJd())
                .put("requirementQuoteInGreeting", validation.requirementQuoteInGreeting());
    }

    private boolean stoppedByUser() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    record MatchedPoint(String requirement, String evidence, String strength) {
    }

    private record GreetingMatch(String evidenceQuote, String requirementQuote) {
    }

    record AiMatchResult(boolean completed, boolean matched,
                         String requirement, String evidence, String reason,
                         List<MatchedPoint> points) {
        private static AiMatchResult completed(boolean matched, String requirement,
                                               String evidence, String reason) {
            List<MatchedPoint> points = evidence == null || evidence.isBlank()
                    ? List.of()
                    : List.of(new MatchedPoint(requirement, evidence, "high"));
            return new AiMatchResult(true, matched, requirement, evidence, reason, points);
        }

        private static AiMatchResult completed(boolean matched, String reason,
                                               List<MatchedPoint> points) {
            List<MatchedPoint> safePoints = points == null ? List.of() : points;
            MatchedPoint first = safePoints.isEmpty() ? null : safePoints.get(0);
            return new AiMatchResult(true, matched,
                    first == null ? "" : first.requirement(),
                    first == null ? "" : first.evidence(),
                    reason, safePoints);
        }

        private static AiMatchResult unavailable() {
            return new AiMatchResult(false, false, "", "", "", List.of());
        }
    }

    private record AiGreetingResult(String message, boolean rejected, String source,
                                    String error, String auditJson) {
        private static AiGreetingResult message(String message, String source) {
            return message(message, source, "{}");
        }

        private static AiGreetingResult message(String message, String source, String auditJson) {
            return new AiGreetingResult(message, false, source, "",
                    nullToEmpty(auditJson));
        }

        private static AiGreetingResult mismatch() {
            return mismatch("{}");
        }

        private static AiGreetingResult mismatch(String auditJson) {
            return new AiGreetingResult(null, true, "ai", "",
                    nullToEmpty(auditJson));
        }

        private static AiGreetingResult deferred(String error) {
            return deferred(error, "{}");
        }

        private static AiGreetingResult deferred(String error, String auditJson) {
            return new AiGreetingResult(null, false, "deferred", nullToEmpty(error),
                    nullToEmpty(auditJson));
        }
    }

    record GreetingValidationResult(String greeting, boolean accepted, boolean lenient,
                                    String reason, int greetingLength,
                                    boolean evidenceQuoteInSource,
                                    boolean evidenceQuoteInGreeting,
                                    boolean requirementQuoteInJd,
                                    boolean requirementQuoteInGreeting) {
        private static GreetingValidationResult rejected(String reason, int greetingLength,
                                                          boolean lenient) {
            return new GreetingValidationResult(null, false, lenient, reason, greetingLength,
                    false, false, false, false);
        }
    }

    private record GreetingQualityCheck(boolean acceptable, String reason) {
        private static GreetingQualityCheck accepted() {
            return new GreetingQualityCheck(true, "");
        }

        private static GreetingQualityCheck rejected(String reason) {
            return new GreetingQualityCheck(false, reason);
        }
    }
    private boolean isAiTemporarilyUnavailable() {
        return System.currentTimeMillis() < aiUnavailableUntilMs;
    }

    private void markAiUnavailable(Throwable error) {
        long delayMs = AiRequestException.retryAfterMs(error);
        markAiUnavailableFor(delayMs > 0 ? delayMs : AI_UNAVAILABLE_FALLBACK_MS);
    }

    private void markAiUnavailableFor(long delayMs) {
        aiUnavailableUntilMs = Math.max(aiUnavailableUntilMs,
                System.currentTimeMillis() + Math.max(0L, delayMs));
    }

    private enum ScreenResult {
        /** AI 明确通过 */
        PASS,
        /** AI / 本地明确拒绝 */
        REJECT,
        /** 用户取消，外层应中止本批循环 */
        STOPPED
    }

    /**
     * 列表页初筛：只根据岗位名/公司/薪资做一次极简判断。
     * AI 超时/失败最多重试 {@link #AI_MAX_ATTEMPTS} 次；额度耗尽等不可重试错误立即停用，
     * 并回退到本地规则，避免把 AI 故障误当成岗位不匹配。
     */
    private ScreenResult preScreenJobTitleByAi(String jobName, String company, String salary, String keyword) {
        if (isObviouslyMismatchedTitle(jobName)) {
            return ScreenResult.REJECT;
        }
        if (isAiTemporarilyUnavailable()) {
            return ScreenResult.PASS;
        }
        String prompt = ""
                + "你在帮一名2027届秋招本科生筛选岗位。求职方向：AI应用工程师（Agent/RAG/大模型应用开发/后端应用），"
                + "不要产品经理、游戏策划、美术、短剧、经营管培、训练师、标注、销售客服，"
                + "实习岗可以投且不卡日薪高低，但优先可转正/留用/校招应届；不要纯兼职、日结。\n"
                + "只根据下面列表信息判断是否值得点开看详情。\n"
                + "搜索词：" + nullToEmpty(keyword) + "\n"
                + "岗位名：" + nullToEmpty(jobName) + "\n"
                + "公司：" + nullToEmpty(company) + "\n"
                + "薪资：" + nullToEmpty(salary) + "\n"
                + "若明显不匹配，只回复 false；若可能匹配，只回复 true。不要输出其他文字。";

        log.info("列表AI初筛开始 | 岗位：{} | 公司：{} | 薪资：{} | 关键词：{}",
                nullToEmpty(jobName), nullToEmpty(company), nullToEmpty(salary), nullToEmpty(keyword));
        long screenStartTs = System.currentTimeMillis();
        int waitSeconds = 3;
        for (int attempt = 1; attempt <= AI_MAX_ATTEMPTS; attempt++) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                return ScreenResult.STOPPED;
            }
            try {
                // 只要 true/false，限制输出长度加快初筛
                String result = aiService.sendRequest(prompt, 16);
                if (result != null && !result.isBlank()) {
                    String trimmed = result.trim().toLowerCase(Locale.ROOT);
                    if (trimmed.equals("false") || trimmed.startsWith("false")) {
                        log.info("列表AI初筛判定 REJECT | 岗位：{} | 耗时：{}ms",
                                nullToEmpty(jobName), System.currentTimeMillis() - screenStartTs);
                        return ScreenResult.REJECT;
                    }
                    log.info("列表AI初筛判定 PASS | 岗位：{} | 耗时：{}ms",
                            nullToEmpty(jobName), System.currentTimeMillis() - screenStartTs);
                    return ScreenResult.PASS;
                }
                log.warn("列表AI初筛无结果，{}秒后重试（第{}/{}次）：{}",
                        waitSeconds, attempt, AI_MAX_ATTEMPTS, jobName);
            } catch (Exception e) {
                if (!AiRequestException.isRetryable(e)) {
                    markAiUnavailable(e);
                    log.warn("列表AI初筛不可用，暂按本地规则继续：{} | {}", jobName, e.getMessage());
                    return ScreenResult.PASS;
                }
                log.warn("列表AI初筛失败，{}秒后重试（第{}/{}次）：{} | {}",
                        waitSeconds, attempt, AI_MAX_ATTEMPTS, jobName, e.getMessage());
            }
            if (attempt >= AI_MAX_ATTEMPTS) {
                break;
            }
            PlaywrightUtil.sleep(waitSeconds);
            // 3 → 5 → 7 → 10
            if (waitSeconds < 10) {
                waitSeconds = Math.min(10, waitSeconds + 2);
            }
        }
        markAiUnavailableFor(AI_RETRY_EXHAUSTED_PAUSE_MS);
        log.warn("列表AI初筛重试耗尽，暂按本地规则继续：{} | 耗时：{}ms",
                jobName, System.currentTimeMillis() - screenStartTs);
        return ScreenResult.PASS;
    }

    /**
     * 本地硬规则：标题一看就不适合「秋招 AI 应用工程师」的岗位。
     * AI 中转超时/挂掉时仍能拦住产品经理、策划、美术等。
     */
    private boolean isObviouslyMismatchedTitle(String jobName) {
        if (jobName == null || jobName.isBlank()) {
            return false;
        }
        String name = jobName.toLowerCase(Locale.ROOT);
        String[] reject = {
                "产品经理", "产品实习", "产品运营",
                "策划", "主美", "美术", "原画", "特效", "动画",
                "短剧", "编导", "文案", "经营", "管培",
                "训练师", "标注", "质检", "众包", "陪练",
                "销售", "客服", "电销", "主播", "带货",
                "老师", "讲师", "教务",
                "游戏ai策划", "ai策划", "ai美术", "ai产品", "ai漫剧", "漫剧",
                "资深", "专家", "总监", "负责人"
        };
        for (String term : reject) {
            if (name.contains(term.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        // 「运营」单独判断：避免误伤「应用」类标题；纯运营岗仍拦截
        if (name.contains("运营") && !name.contains("应用")) {
            return true;
        }
        return false;
    }

    static String findDescriptionExclusion(String desc) {
        String blob = nullToEmpty(desc).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        for (String term : DESCRIPTION_EXCLUSION_TERMS) {
            if (blob.contains(term.toLowerCase(Locale.ROOT))) {
                return term;
            }
        }
        return null;
    }

    static String findCohortExclusion(String jobName, String desc) {
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("(?<!\\d)(20)?(\\d{2})届");
        java.util.List<Integer> titleYears = extractCohortYears(pattern, nullToEmpty(jobName));
        if (!titleYears.isEmpty() && !titleYears.contains(2027)) {
            return "岗位限定" + titleYears.get(0) + "届";
        }
        for (String sentence : nullToEmpty(desc).split("[。！？；\\n]")) {
            if (!containsAny(sentence, "仅限", "只招", "只接受", "面向")) continue;
            java.util.List<Integer> years = extractCohortYears(pattern, sentence);
            if (!years.isEmpty() && !years.contains(2027)) {
                return "岗位限定" + years.get(0) + "届";
            }
        }
        return null;
    }

    private static java.util.List<Integer> extractCohortYears(
            java.util.regex.Pattern pattern, String text) {
        java.util.List<Integer> years = new java.util.ArrayList<>();
        java.util.regex.Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            int year = Integer.parseInt(matcher.group(2));
            year += year < 70 ? 2000 : 1900;
            if (!years.contains(year)) years.add(year);
        }
        return years;
    }

    private boolean isCasualPartTime(String jobName, String salary, String desc) {
        String blob = jobFilterBlob(jobName, salary, desc);
        return containsAny(blob, "兼职", "日结", "小时工");
    }

    private boolean looksLikeInternship(String jobName, String salary) {
        String blob = jobFilterBlob(jobName, salary, null);
        if (!containsAny(blob, "实习", "intern")) {
            return false;
        }
        // 月薪K格式(如8-12K)说明是正式岗，标题里的实习可能是HR误标
        String s = nullToEmpty(salary).toLowerCase(Locale.ROOT);
        if (s.contains("k") && !s.contains("天") && !s.contains("日")) {
            return false;
        }
        return true;
    }

    private boolean hasConversionHint(String jobName, String salary, String desc) {
        String blob = jobFilterBlob(jobName, salary, desc);
        return containsAny(blob, "转正", "可留用", "留用机会", "实习期满", "转全职", "校招", "秋招", "应届");
    }

    private static String jobFilterBlob(String jobName, String salary, String desc) {
        return (nullToEmpty(jobName) + " " + nullToEmpty(salary) + " " + nullToEmpty(desc))
                .toLowerCase(Locale.ROOT);
    }

    private static boolean containsAny(String blob, String... marks) {
        for (String mark : marks) {
            if (blob.contains(mark.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private boolean isInternshipOrPartTime(String jobName, String salary) {
        return isCasualPartTime(jobName, salary, null) || looksLikeInternship(jobName, salary);
    }

    private String safeCardText(Locator card, String selector) {
        try {
            Locator node = card.locator(selector).first();
            if (node.count() == 0) {
                return null;
            }
            String text = node.textContent();
            return text != null ? text.trim() : null;
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "读取岗位卡片");
            return null;
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private String buildDefaultPrompt(String introduce, String keyword, String jobName, String jd) {
        return "请仔细阅读候选人完整简历，结合岗位JD生成简洁友好的中文打招呼语，不超过60字。"
                + "从简历中挑选与该岗位最相关的1-2点经历或技能，不要罗列整份简历，"
                + "不要在打招呼语中出现手机号、邮箱、GitHub等联系方式，不要编造简历中没有的经历："
                + "只输出最终打招呼语纯文本，不要输出 JSON、Markdown、代码块或解释。\n"
                + "简历：\n" + introduce + "\n"
                + "关键词：" + keyword + "\n"
                + "职位名称：" + jobName + "\n"
                + "职位描述：" + jd + "\n"
                + "参考语：" + config.getSayHi() + "\n"
                + "若岗位与简历明显不匹配，只回复 false";
    }

    private String buildMatchPrompt(String customPrompt, String introduce, String keyword,
                                    String jobName, String jd) {
        String customRules = "";
        if (customPrompt != null && !customPrompt.isBlank()) {
            try {
                customRules = String.format(customPrompt, nullToEmpty(introduce),
                        nullToEmpty(keyword), nullToEmpty(jobName), nullToEmpty(jd),
                        nullToEmpty(config.getSayHi()));
            } catch (Exception ignored) {
                customRules = customPrompt;
            }
            customRules = customRules
                    .replace("只输出最终打招呼语纯文本，不要输出 JSON、Markdown、代码块或解释。", "")
                    .replace("若岗位与简历明显不匹配，只回复 false", "")
                    .replace("不超过60字", "")
                    .replaceAll("80\\s*[-—~–]\\s*120\\s*字", "");
        }
        return "你负责判断简历与 BOSS 岗位是否值得投递，并建立岗位要求与简历证据的对应关系。\n"
                + "只输出一个 JSON 对象，不要 Markdown，不要解释。"
                + "JSON 对象必须包含 match 布尔值、matched_capabilities 数组和 reason 字符串。\n"
                + "matched_capabilities 需要提取 3-5 项最关键的岗位要求，每项包含 requirement、evidence、strength。"
                + "requirement 必须逐字摘自 JD 中的一个具体工作场景、交付任务或要解决的问题，"
                + "不要只写“熟悉某技术”“有某经验”这类能力标签；"
                + "evidence 必须逐字摘自简历原文，是连续出现的3-160字项目、技术或经历片段，"
                + "不能概括、改写或拼接，不能编造；strength 只能是 high、medium、low。"
                + "同一份简历可以用不同原文片段对应不同要求，但不得把多个不连续句子拼成一条 evidence。\n"
                + "若明确不匹配，输出 match=false，matched_capabilities 可为空数组。\n"
                + "候选人简历：\n" + nullToEmpty(introduce) + "\n"
                + "搜索关键词：" + nullToEmpty(keyword) + "\n"
                + "岗位名称：" + nullToEmpty(jobName) + "\n"
                + "岗位描述：" + nullToEmpty(jd) + "\n"
                + "补充筛选规则（其输出招呼语的格式和长度要求已被上方的 JSON 规则覆盖）：\n"
                + customRules;
    }

    static String buildGreetingPrompt(String company, String jobName, String jd,
                                      List<MatchedPoint> points,
                                      Collection<String> recentOpenings,
                                      String referenceGreeting) {
        StringBuilder pointText = new StringBuilder();
        int index = 1;
        for (MatchedPoint point : points == null ? List.<MatchedPoint>of() : points) {
            pointText.append(index++).append(". 岗位要求：")
                    .append(nullToEmpty(point.requirement()))
                    .append("\n   简历证据：")
                    .append(nullToEmpty(point.evidence()))
                    .append("\n");
        }
        StringBuilder recent = new StringBuilder();
        if (recentOpenings != null) {
            for (String opening : recentOpenings) {
                if (opening == null || opening.isBlank()) continue;
                if (recent.length() > 0) recent.append("；");
                recent.append(opening);
            }
        }
        return "你在替一名正在找工作的求职者写 BOSS 直聘的第一条消息。"
                + "用求职者本人的口吻，不要扮演招聘顾问，也不要用面试官的语气考对方。\n"
                + "先看明白岗位每天要做什么，再从下面已核验的\"岗位要求→简历证据\"中"
                + "选择 2-3 组最能证明胜任力的内容，自然合成一条消息。\n\n"
                + "公司：" + nullToEmpty(company) + "\n"
                + "岗位：" + nullToEmpty(jobName) + "\n"
                + "岗位描述：" + truncateForPrompt(jd, 2800) + "\n"
                + "已核验的岗位要求与简历证据：\n" + pointText + "\n"
                + "最近使用过的招呼语开头，禁止照搬："
                + (recent.length() == 0 ? "无" : recent) + "\n\n"
                + "写法：\n"
                + "- 有至少 2 组可用内容时，必须覆盖 2-3 组不同的要求与证据；有数字、准确率、耗时、成本或交付结果时优先写结果。\n"
                + "- 先用\"我\"讲真实做过的事，再连接岗位需要解决的具体任务。\n"
                + "- 像真做过事的人聊天，不列技术栈，不写成简历摘要，不使用固定模板。\n"
                + "- " + PREFERRED_GREETING_MIN + "-" + PREFERRED_GREETING_MAX
                + "字最合适、更接近真人打招呼；硬性范围30-160字，超过90字一律视为偏长。\n"
                + "- 优先只保留最相关的 1-2 组证据，把最关键的一件事说清楚；不要为了覆盖两组内容而写长。\n"
                + "- 只能使用岗位描述和简历里真实出现过的动作/结果；不得添加\"按状态\"\"自动\"\"动态\"\"优先\"等简历与JD都没有的操作性推断。\n"
                + "- 不要重复岗位标题，不要编造经历或结果。\n\n"
                + "- 如果最近开头键中已经出现\"我做过\"\"我用过\"\"我参与过\"\"我负责过\"，"
                + "禁止再次用这些结构开场，改为从具体项目场景或结果起句。\n\n"
                + "内部输出格式：只返回 JSON，字段为 greeting、used_matches。\n"
                + "used_matches 是包含 2-3 项的数组；每项有 evidence_quote 和 requirement_quote，"
                + "必须分别逐字复制上面不同组中的简历证据和岗位要求，单条引用通常不超过40字，"
                + "不能改写、拼接或跨组组合。\n"
                + "greeting 必须让每一组所选证据和岗位要求在语义上都能对应上，而不是只写其中一组。"
                + "不能写空话，不能满足时返回空 greeting。\n"
                + "语气只可参考，不得照抄：" + nullToEmpty(referenceGreeting);
    }

    static AiMatchResult parseMatchResult(String raw) {
        if (raw == null || raw.isBlank()) return null;
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JSONObject json = new JSONObject(raw.substring(start, end + 1));
            Object value = json.opt("match");
            boolean matched;
            if (value instanceof Boolean) {
                matched = (Boolean) value;
            } else {
                String text = String.valueOf(value).trim().toLowerCase(Locale.ROOT);
                if ("true".equals(text)) matched = true;
                else if ("false".equals(text)) matched = false;
                else return null;
            }
            String reason = truncateForPrompt(json.optString("reason", "").trim(), 80);
            List<MatchedPoint> points = new ArrayList<>();
            org.json.JSONArray capabilities = json.optJSONArray("matched_capabilities");
            if (capabilities == null) capabilities = json.optJSONArray("matched_evidence");
            if (capabilities != null) {
                for (int i = 0; i < capabilities.length() && points.size() < 5; i++) {
                    JSONObject item = capabilities.optJSONObject(i);
                    if (item == null) continue;
                    String requirement = truncateForPrompt(
                            item.optString("requirement", "").trim(), 180);
                    String evidence = truncateForPrompt(
                            item.optString("evidence", "").trim(), 260);
                    if (requirement.isBlank() || evidence.isBlank()) continue;
                    String strength = item.optString("strength", "medium").trim();
                    points.add(new MatchedPoint(requirement, evidence, strength));
                }
            }
            if (points.isEmpty()) {
                String requirement = truncateForPrompt(
                        json.optString("requirement", "").trim(), 180);
                String evidence = truncateForPrompt(
                        json.optString("evidence", "").trim(), 260);
                if (!requirement.isBlank() && !evidence.isBlank()) {
                    points.add(new MatchedPoint(requirement, evidence, "high"));
                }
            }
            if (matched && points.isEmpty()) return null;
            return AiMatchResult.completed(matched, reason, points);
        } catch (Exception ignored) {
            return null;
        }
    }

    static boolean isGreetingQualityAcceptable(String raw) {
        return checkGreetingQuality(raw).acceptable();
    }

    private static GreetingQualityCheck checkGreetingQuality(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.length() < 30) {
            return GreetingQualityCheck.rejected("招呼语过短，内容不完整");
        }
        if (text.length() > 160) {
            return GreetingQualityCheck.rejected("招呼语过长，可能混入解释或调试内容");
        }
        String normalized = text.replace(" ", "").replace(',', '，').toLowerCase(Locale.ROOT);
        if (normalized.startsWith("您好，看到岗位") || normalized.startsWith("您好，看到这个岗位")
                || normalized.startsWith("您好，我对这个") || normalized.startsWith("您好，我关注到")) {
            return GreetingQualityCheck.rejected("使用了模板化开场");
        }
        if (text.contains("希望进一步沟通") || text.contains("期待进一步沟通")
                || text.contains("期待沟通") || text.contains("非常希望加入团队")
                || text.contains("进一步了解这个岗位") || text.contains("发展空间")) {
            return GreetingQualityCheck.rejected("包含空泛沟通套话");
        }
        if (text.contains("相关项目") || text.contains("相关经验")
                || text.contains("相关技术") || text.contains("项目经验")) {
            return GreetingQualityCheck.rejected("包含泛化经历表述");
        }
        if (isTechStackDump(text, normalized)) {
            return GreetingQualityCheck.rejected("只有技术栈堆砌，没有具体结果");
        }
        return GreetingQualityCheck.accepted();
    }
    private static boolean isTechStackDump(String text, String normalized) {
        String[] techTerms = {"langchain", "langgraph", "rag", "fastapi", "agent",
                "python", "react", "vue", "docker", "kubernetes", "mcp"};
        int techCount = 0;
        for (String term : techTerms) if (normalized.contains(term)) techCount++;
        if (techCount < 4) return false;
        String lower = nullToEmpty(text).toLowerCase(Locale.ROOT);
        String[] outcomeTerms = {"提升", "降低", "减少", "跑通", "上线", "交付", "落地",
                "稳定", "效果", "结果", "命中率", "耗时", "成本", "准确率", "召回率", "完成"};
        for (String term : outcomeTerms) {
            if (lower.contains(term)) return false;
        }
        return true;
    }

    static GreetingValidationResult parseGroundedGreeting(String raw, String requirement,
                                                          String evidence) {
        return parseGroundedGreeting(raw, requirement, evidence, false);
    }

    static GreetingValidationResult parseGroundedGreeting(String raw, String requirement,
                                                          String evidence, boolean lenient) {
        return parseGroundedGreeting(raw,
                List.of(new MatchedPoint(requirement, evidence, "high")), lenient);
    }

    static GreetingValidationResult parseGroundedGreeting(String raw,
                                                           List<MatchedPoint> points,
                                                           boolean lenient) {
        if (raw == null || raw.isBlank() || points == null || points.isEmpty()) {
            return GreetingValidationResult.rejected("模型输出为空", 0, lenient);
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return GreetingValidationResult.rejected("未找到JSON对象", 0, lenient);
        }

        JSONObject object;
        try {
            object = new JSONObject(raw.substring(start, end + 1));
        } catch (Exception error) {
            return GreetingValidationResult.rejected(
                    "JSON解析失败: " + error.getMessage(), 0, lenient);
        }

        String greeting = object.optString("greeting", "").trim();
        if (greeting.isEmpty()) {
            return GreetingValidationResult.rejected("greeting字段为空", 0, lenient);
        }


        List<GreetingMatch> matches = parseGreetingMatches(object);
        int minimumMatches = points.size() >= 2 ? 2 : 1;
        if (matches.size() < minimumMatches) {
            return GreetingValidationResult.rejected(
                    "只覆盖 " + matches.size() + " 组要求与证据；至少需要 "
                            + minimumMatches + " 组", greeting.length(), lenient);
        }
        int greetingLength = greeting.length();
        String greetingText = normalizeForGrounding(greeting);
        GreetingQualityCheck quality = checkGreetingQuality(greeting);
        List<String> reasons = new ArrayList<>();
        if (!quality.acceptable()) {
            reasons.add(quality.reason());
        }
        Set<String> distinctEvidence = new HashSet<>();
        Set<String> distinctRequirements = new HashSet<>();
        boolean firstEvidenceQuoteInSource = false;
        boolean firstEvidenceQuoteInGreeting = false;
        boolean firstRequirementQuoteInJd = false;
        boolean firstRequirementQuoteInGreeting = false;
        int checkedMatches = 0;
        for (GreetingMatch match : matches) {
            checkedMatches++;
            String evidenceQuoteText = normalizeForGrounding(match.evidenceQuote());
            String requirementQuoteText = normalizeForGrounding(match.requirementQuote());
            MatchedPoint source = findGreetingMatch(points, evidenceQuoteText,
                    requirementQuoteText, lenient);
            if (source == null) {
                reasons.add("第 " + checkedMatches + " 组引用不是同一组原文");
                continue;
            }
            String evidenceText = normalizeForGrounding(source.evidence());
            String requirementText = normalizeForGrounding(source.requirement());
            boolean evidenceQuoteInSource = evidenceQuoteText.length() >= 3
                    && evidenceText.contains(evidenceQuoteText);
            boolean evidenceQuoteInGreeting = evidenceQuoteText.length() >= 3
                    && greetingText.contains(evidenceQuoteText);
            boolean requirementQuoteInJd = requirementQuoteText.length() >= 2
                    && requirementText.contains(requirementQuoteText);
            boolean requirementQuoteInGreeting = requirementQuoteText.length() >= 2
                    && greetingText.contains(requirementQuoteText);
            if (checkedMatches == 1) {
                firstEvidenceQuoteInSource = evidenceQuoteInSource;
                firstEvidenceQuoteInGreeting = evidenceQuoteInGreeting;
                firstRequirementQuoteInJd = requirementQuoteInJd;
                firstRequirementQuoteInGreeting = requirementQuoteInGreeting;
            }
            if (!isEvidenceGrounded(lenient, greetingText, evidenceText,
                    evidenceQuoteText, evidenceQuoteInSource, evidenceQuoteInGreeting)) {
                reasons.add("第 " + checkedMatches + " 组简历证据"
                        + (lenient ? "未被招呼语有效支持" : "未在招呼语中准确体现"));
            }
            if (!isRequirementGrounded(lenient, greetingText, requirementText,
                    requirementQuoteText, requirementQuoteInJd,
                    requirementQuoteInGreeting)) {
                reasons.add("第 " + checkedMatches + " 组岗位要求"
                        + (lenient ? "未在招呼语中有效体现" : "未在招呼语中准确体现"));
            }
            distinctEvidence.add(evidenceQuoteText);
            distinctRequirements.add(requirementQuoteText);
        }
        if (distinctEvidence.size() < minimumMatches
                || distinctRequirements.size() < minimumMatches) {
            reasons.add("所选内容不是 " + minimumMatches + " 组不同的岗位要求与简历证据");
        }

        if (!reasons.isEmpty()) {
            return new GreetingValidationResult(null, false, lenient,
                    String.join("；", reasons), greetingLength,
                    firstEvidenceQuoteInSource, firstEvidenceQuoteInGreeting,
                    firstRequirementQuoteInJd, firstRequirementQuoteInGreeting);
        }
        return new GreetingValidationResult(greeting, true, lenient,
                (lenient ? "宽松校验通过" : "严格校验通过")
                        + "，覆盖 " + distinctEvidence.size() + " 组", greetingLength,
                firstEvidenceQuoteInSource, firstEvidenceQuoteInGreeting,
                firstRequirementQuoteInJd, firstRequirementQuoteInGreeting);
    }

    private static List<GreetingMatch> parseGreetingMatches(JSONObject object) {
        List<GreetingMatch> matches = new ArrayList<>();
        JSONArray usedMatches = object.optJSONArray("used_matches");
        if (usedMatches != null) {
            for (int i = 0; i < usedMatches.length() && matches.size() < 3; i++) {
                JSONObject item = usedMatches.optJSONObject(i);
                if (item == null) continue;
                String evidenceQuote = item.optString("evidence_quote", "").trim();
                String requirementQuote = item.optString("requirement_quote", "").trim();
                if (!evidenceQuote.isEmpty() && !requirementQuote.isEmpty()) {
                    matches.add(new GreetingMatch(evidenceQuote, requirementQuote));
                }
            }
        }
        if (matches.isEmpty()) {
            String evidenceQuote = object.optString("used_evidence_quote", "").trim();
            String requirementQuote = object.optString("used_requirement_quote", "").trim();
            if (!evidenceQuote.isEmpty() && !requirementQuote.isEmpty()) {
                matches.add(new GreetingMatch(evidenceQuote, requirementQuote));
            }
        }
        return matches;
    }

    private static MatchedPoint findGreetingMatch(List<MatchedPoint> points,
                                                   String evidenceQuote,
                                                   String requirementQuote,
                                                   boolean lenient) {
        MatchedPoint requirementFallback = null;
        MatchedPoint evidenceFallback = null;
        for (MatchedPoint point : points) {
            String sourceEvidence = normalizeForGrounding(point.evidence());
            String sourceRequirement = normalizeForGrounding(point.requirement());
            if (evidenceQuote.length() >= 3 && requirementQuote.length() >= 2
                    && sourceEvidence.contains(evidenceQuote)
                    && sourceRequirement.contains(requirementQuote)) {
                return point;
            }
            if (lenient && requirementFallback == null && requirementQuote.length() >= 2
                    && sourceRequirement.contains(requirementQuote)) {
                requirementFallback = point;
            }
            if (lenient && evidenceFallback == null && evidenceQuote.length() >= 3
                    && sourceEvidence.contains(evidenceQuote)) {
                evidenceFallback = point;
            }
        }
        return requirementFallback != null ? requirementFallback : evidenceFallback;
    }

    private static String evidenceGroundingFailure(String quote, boolean inSource,
                                                    boolean inGreeting) {
        if (quote.length() < 3) return "证据引用长度不足";
        if (!inSource) return "证据引用不是简历原文";
        if (!inGreeting) return "证据引用未出现在招呼语中";
        return "证据引用过于泛化";
    }

    private static String requirementGroundingFailure(String quote, boolean inJd,
                                                       boolean inGreeting) {
        if (quote.length() < 2) return "岗位要求引用长度不足";
        if (!inJd) return "岗位要求引用不是JD原文";
        if (!inGreeting) return "岗位要求未在招呼语中体现";
        return "岗位要求引用过于泛化";
    }

    private static boolean isEvidenceGrounded(boolean lenient, String greetingText,
                                              String evidenceText, String evidenceQuoteText,
                                              boolean quoteInSource, boolean quoteInGreeting) {
        if (lenient) {
            if (quoteInSource && quoteInGreeting
                    && isStrongEvidenceQuote(evidenceQuoteText)) {
                return true;
            }
            return hasMeaningfulEvidenceOverlap(greetingText, evidenceText);
        }
        return quoteInSource && quoteInGreeting
                && !isGenericGroundingPhrase(evidenceQuoteText);
    }

    private static boolean isStrongEvidenceQuote(String quote) {
        if (quote.length() >= 4 && quote.matches(".*[\\p{IsHan}].*")
                && !isGenericGroundingPhrase(quote)) {
            return true;
        }
        int anchorCount = 0;
        for (String term : quote.split("[^a-z0-9+#]+")) {
            if (term.length() >= 3) anchorCount++;
        }
        return anchorCount >= 2;
    }

    private static boolean isRequirementGrounded(boolean lenient, String greetingText,
                                                  String requirementText,
                                                  String requirementQuoteText,
                                                  boolean quoteInJd,
                                                  boolean quoteInGreeting) {
        if (lenient) {
            if (quoteInJd && !isGenericGroundingPhrase(requirementQuoteText)
                    && (quoteInGreeting
                    || sharesRequirementKeyword(greetingText, requirementQuoteText))) {
                return true;
            }
            return hasMeaningfulRequirementOverlap(greetingText, requirementText);
        }
        return quoteInJd && !isGenericGroundingPhrase(requirementQuoteText)
                && (quoteInGreeting
                || sharesRequirementKeyword(greetingText, requirementQuoteText));
    }

    static boolean isGreetingGrounded(String greeting, String evidence, String evidenceQuote,
                                      String requirement, String requirementQuote) {
        return isGreetingGrounded(greeting, evidence, evidenceQuote,
                requirement, requirementQuote, false);
    }

    static boolean isGreetingGrounded(String greeting, String evidence, String evidenceQuote,
                                      String requirement, String requirementQuote,
                                      boolean lenient) {
        String greetingText = normalizeForGrounding(greeting);
        String evidenceText = normalizeForGrounding(evidence);
        String evidenceQuoteText = normalizeForGrounding(evidenceQuote);
        String requirementText = normalizeForGrounding(requirement);
        String requirementQuoteText = normalizeForGrounding(requirementQuote);
        boolean evidenceQuoteInSource = evidenceQuoteText.length() >= 3
                && evidenceText.contains(evidenceQuoteText);
        boolean evidenceQuoteInGreeting = evidenceQuoteText.length() >= 3
                && greetingText.contains(evidenceQuoteText);
        boolean requirementQuoteInJd = requirementQuoteText.length() >= 2
                && requirementText.contains(requirementQuoteText);
        boolean requirementQuoteInGreeting = requirementQuoteText.length() >= 2
                && greetingText.contains(requirementQuoteText);
        return isEvidenceGrounded(lenient, greetingText, evidenceText, evidenceQuoteText,
                evidenceQuoteInSource, evidenceQuoteInGreeting)
                && isRequirementGrounded(lenient, greetingText, requirementText,
                requirementQuoteText, requirementQuoteInJd, requirementQuoteInGreeting);
    }

    static boolean isVerbatimFragment(String source, String fragment, int minLength) {
        String normalizedSource = normalizeForGrounding(source);
        String normalizedFragment = normalizeForGrounding(fragment);
        return normalizedFragment.length() >= minLength
                && normalizedSource.contains(normalizedFragment);
    }

    private static boolean hasMeaningfulEvidenceOverlap(String greeting, String evidence) {
        String common = longestCommonHanSubstring(greeting, evidence);
        if (common.length() >= 4 && !isGenericGroundingPhrase(common)) return true;
        return sharedAnchorCount(greeting, evidence) >= 2;
    }

    private static boolean hasMeaningfulRequirementOverlap(String greeting,
                                                            String requirement) {
        String common = longestCommonHanSubstring(greeting, requirement);
        if (common.length() >= 4 && !isGenericGroundingPhrase(common)) return true;
        return sharedAnchorCount(greeting, requirement) >= 2;
    }

    private static int sharedAnchorCount(String greeting, String source) {
        int count = 0;
        for (String term : source.split("[^a-z0-9+#]+")) {
            if (term.length() >= 3 && greeting.contains(term)) count++;
        }
        String[] outcomes = {"提升", "降低", "减少", "跑通", "上线", "交付", "落地",
                "稳定", "效果", "命中率", "耗时", "成本", "准确率", "召回率", "完成"};
        for (String term : outcomes) {
            if (source.contains(term) && greeting.contains(term)) count++;
        }
        return count;
    }

    private static String longestCommonHanSubstring(String left, String right) {
        int best = 0;
        int bestStart = 0;
        int[] previous = new int[right.length() + 1];
        for (int i = 1; i <= left.length(); i++) {
            int[] current = new int[right.length() + 1];
            for (int j = 1; j <= right.length(); j++) {
                if (left.charAt(i - 1) != right.charAt(j - 1)) continue;
                if (Character.UnicodeScript.of(left.charAt(i - 1))
                        == Character.UnicodeScript.HAN) {
                    current[j] = previous[j - 1] + 1;
                    if (current[j] > best) {
                        best = current[j];
                        bestStart = i - best;
                    }
                }
            }
            previous = current;
        }
        return best == 0 ? "" : left.substring(bestStart, bestStart + best);
    }

    private static boolean sharesRequirementKeyword(String greeting, String requirement) {
        for (String term : requirement.split("[^a-z0-9+#]+")) {
            if (term.length() >= 2 && greeting.contains(term)) return true;
        }
        List<String> stopWords = Arrays.asList("负责", "熟悉", "具备", "要求", "优先", "相关",
                "工作", "岗位", "能力", "经验", "以及", "能够", "参与", "使用", "开发");
        for (int i = 0; i < requirement.length() - 1; i++) {
            String pair = requirement.substring(i, i + 2);
            if (greeting.contains(pair) && !stopWords.contains(pair)) return true;
        }
        return false;
    }

    private static boolean isGenericGroundingPhrase(String value) {
        return value.equals("项目") || value.equals("经验") || value.equals("相关项目")
                || value.equals("相关经验") || value.equals("开发经验") || value.equals("项目经验")
                || value.equals("岗位要求") || value.equals("工作内容") || value.equals("相关技术")
                || value.equals("工作经验") || value.equals("项目开发");
    }

    private static String normalizeForGrounding(String value) {
        return nullToEmpty(value).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{IsHan}a-z0-9+#]", "");
    }

    static String compactGreeting(String raw) {
        String text = nullToEmpty(raw).trim();
        if (text.isEmpty()) return "";
        if (text.length() <= MAX_GREETING_LENGTH) {
            return text.length() < MIN_GREETING_LENGTH ? "" : text;
        }
        String prefix = text.substring(0, MAX_GREETING_LENGTH);
        int sentenceEnd = lastBoundary(prefix, "。！？!?；;", MIN_GREETING_LENGTH,
                MAX_GREETING_LENGTH);
        if (sentenceEnd >= MIN_GREETING_LENGTH) {
            return prefix.substring(0, sentenceEnd + 1).trim();
        }
        int comma = lastBoundary(prefix, "，,；;", MIN_GREETING_LENGTH,
                MAX_GREETING_LENGTH);
        if (comma >= MIN_GREETING_LENGTH) {
            return prefix.substring(0, comma).trim() + "。";
        }
        return text.substring(0, MAX_GREETING_LENGTH - 1).trim() + "。";
    }

    static String compactGreetingTo(String raw, int maxLength) {
        String text = nullToEmpty(raw).trim();
        if (text.isEmpty()) return "";
        if (text.length() <= maxLength) return text;
        String prefix = text.substring(0, maxLength);
        int sentenceEnd = lastBoundary(prefix, "。！？!?；;",
                MIN_GREETING_LENGTH, maxLength);
        if (sentenceEnd >= MIN_GREETING_LENGTH) {
            return prefix.substring(0, sentenceEnd + 1).trim();
        }
        int comma = lastBoundary(prefix, "，,；;", MIN_GREETING_LENGTH,
                maxLength);
        if (comma >= MIN_GREETING_LENGTH) {
            return prefix.substring(0, comma).trim() + "。";
        }
        return text.substring(0, maxLength - 1).trim() + "。";
    }

    private static GreetingValidationResult validateCompactedGreeting(
            String raw, List<MatchedPoint> points, boolean lenient) {
        if (raw == null || raw.isBlank() || points == null || points.isEmpty()) {
            return null;
        }
        try {
            int start = raw.indexOf('{');
            int end = raw.lastIndexOf('}');
            if (start < 0 || end <= start) return null;
            JSONObject object = new JSONObject(raw.substring(start, end + 1));
            String greeting = object.optString("greeting", "").trim();
            if (greeting.isEmpty() || greeting.length() <= COMPACT_GREETING_MAX) {
                return null;
            }
            object.put("greeting",
                    compactGreetingTo(greeting, COMPACT_GREETING_MAX));
            return parseGroundedGreeting(object.toString(), points, lenient);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int lastBoundary(String text, String boundaries, int minimumIndex) {
        return lastBoundary(text, boundaries, minimumIndex, MAX_GREETING_LENGTH);
    }

    private static int lastBoundary(String text, String boundaries,
                                    int minimumIndex, int maxLength) {
        int limit = Math.min(text.length(), maxLength);
        for (int i = limit - 1; i >= minimumIndex; i--) {
            if (boundaries.indexOf(text.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }

    private static String truncateForPrompt(String text, int max) {
        String value = nullToEmpty(text);
        return value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * 清洗 AI 返回，避免把接口整包 JSON / 结构化对象原样打进 Boss 聊天框。
     * @return 纯文本招呼语；无法安全使用时返回 null（由上层重试或回退 sayHi）
     */
    private String sanitizeGreetingText(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        // 去掉 ```json ... ``` / ``` ... ```
        if (text.startsWith("```")) {
            int firstNl = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstNl > 0 && lastFence > firstNl) {
                text = text.substring(firstNl + 1, lastFence).trim();
            }
        }

        // 整包 API 响应特征：绝不能发出去
        if (looksLikeApiResponseJson(text)) {
            return null;
        }

        // 模型有时返回 {"greeting":"..."} / {"message":"..."} 等
        if (text.startsWith("{") && text.endsWith("}")) {
            try {
                org.json.JSONObject obj = new org.json.JSONObject(text);
                for (String key : new String[]{"greeting", "message", "content", "sayHi", "text", "reply"}) {
                    String v = obj.optString(key, "").trim();
                    if (!v.isEmpty() && !looksLikeApiResponseJson(v)) {
                        text = v;
                        break;
                    }
                }
                // 仍是对象且无可用字段 → 拒绝
                if (text.startsWith("{") && text.endsWith("}")) {
                    return null;
                }
            } catch (Exception ignore) {
                // 不是合法 JSON，当普通文本继续
            }
        }

        // 过长且像 JSON/调试输出，拒绝（正常招呼语应很短）
        if (text.length() > 300 && (text.contains("\"choices\"") || text.contains("\"output\"")
                || text.contains("\"usage\"") || text.contains("prompt_tokens"))) {
            return null;
        }
        if (text.length() > 500) {
            log.warn("AI招呼语过长({}字)，截断前220字使用", text.length());
            text = text.substring(0, 220).trim();
        }
        return text.isEmpty() ? null : text;
    }

    private boolean looksLikeApiResponseJson(String text) {
        if (text == null) {
            return false;
        }
        String t = text.trim();
        if (!(t.startsWith("{") || t.startsWith("["))) {
            return false;
        }
        String lower = t.toLowerCase(Locale.ROOT);
        return lower.contains("\"choices\"")
                || lower.contains("\"output\"")
                || lower.contains("\"output_text\"")
                || lower.contains("\"prompt_tokens\"")
                || lower.contains("\"completion_tokens\"")
                || lower.contains("\"object\":\"chat.completion\"")
                || lower.contains("\"object\":\"response\"")
                || (lower.contains("\"id\"") && (lower.contains("chatcmpl") || lower.contains("\"resp_")));
    }

    /**
     * 新开标签打开岗位详情；frame 瞬时失效时重试，避免一次异常毁掉整个关键词。
     */
    private Page openDetailPageWithRetry(String detailUrl, Job job) {
        Page detailPage = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                if (detailPage != null) {
                    try { detailPage.close(); } catch (Exception ignore) {}
                    detailPage = null;
                }
                detailPage = playwrightManager.newBossBackgroundPage(page);
                detailPage.navigate(detailUrl, new Page.NavigateOptions()
                        .setTimeout(45_000)
                        .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED));
                tuckBrowserAway();
                // 导航后只做一次故障检查。详情 DOM 暂未出现时交给下面原有的
                // “立即沟通”按钮最多 5 秒等待，不再额外固定等 10 秒。
                validatePage(detailPage, BossPageState.Stage.JOB_DETAIL, "打开岗位详情");
                return detailPage;
            } catch (Exception e) {
                throwIfBrowserSessionClosed(e, "打开岗位详情");
                if (isStaleObjectError(e) && attempt < 3) {
                    log.warn("打开详情页碰到失效 frame，重试({}/3) | 岗位：{} | {}",
                            attempt, job.getJobName(), e.getMessage());
                    PlaywrightUtil.sleep(1);
                    continue;
                }
                if (detailPage != null) {
                    try {
                        // 导航调用可能超时，但页面本身已经加载完成；只有业务页面校验通过才允许继续。
                        validatePage(detailPage, BossPageState.Stage.JOB_DETAIL,
                                "打开岗位详情异常后");
                        log.warn("打开详情页调用报错，但详情页面校验通过，继续使用当前页面 | 岗位：{} | {}",
                                job.getJobName(), e.getMessage());
                        return detailPage;
                    } catch (BrowserPageInvalidException pageInvalid) {
                        throw pageInvalid;
                    } catch (Exception validationError) {
                        throw new BrowserPageInvalidException(
                                "打开岗位详情失败，且无法确认详情页面是否可用。"
                                        + "本次投递已终止，请检查浏览器和 BOSS 页面后重新开始",
                                validationError);
                    }
                }
                throw new BrowserPageInvalidException(
                        "打开岗位详情页失败（" + nullToEmpty(e.getMessage())
                                + "）。本次投递已终止，请检查浏览器和 BOSS 页面后重新开始",
                        e);
            }
        }
        throw new BrowserPageInvalidException(
                "打开岗位详情页重试耗尽。本次投递已终止，请检查浏览器和 BOSS 页面后重新开始");
    }

    /** wait_time 没配或配得不合法时用的秒数（对齐主流脚本约 60 秒一次） */
    private static final int DEFAULT_WAIT_TIME_SECONDS = 60;
    /** 配置再小也不低于这个值 */
    private static final int MIN_WAIT_TIME_SECONDS = 30;

    /**
     * 取配置里的 wait_time（秒），非法值一律退回默认值。
     */
    private int resolveWaitTimeSeconds() {
        try {
            String raw = config == null ? null : config.getWaitTime();
            if (raw != null && !raw.isBlank()) {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed > 0) {
                    return Math.max(parsed, MIN_WAIT_TIME_SECONDS);
                }
            }
        } catch (NumberFormatException ignored) {
            // 配置里塞了非数字，用默认值
        }
        return DEFAULT_WAIT_TIME_SECONDS;
    }

    /**
     * 点开过详情后的冷却。
     * 打招呼走较长随机间隔；过滤跳过也要停几秒，不能连点 detail 接口。
     */
    private void coolDownAfterCard(boolean greeted) {
        if (greeted) {
            pauseBetweenJobs();
            int extra = ThreadLocalRandom.current().nextInt(10, 26);
            log.info("打招呼后额外冷却 {} 秒", extra);
            PlaywrightUtil.sleep(extra);
            greetsSinceBatchRest++;
            if (greetsSinceBatchRest >= batchGreetSize()) {
                int min = batchRestMinSeconds();
                int max = batchRestMaxSeconds();
                int rest = min >= max ? min : ThreadLocalRandom.current().nextInt(min, max + 1);
                log.info("本批已打招呼 {} 个，强制休息 {} 秒（防风控）", greetsSinceBatchRest, rest);
                if (progressCallback != null) {
                    progressCallback.accept("本批已达 " + greetsSinceBatchRest + " 个，休息 " + rest + " 秒后再继续",
                            successGreetingCount, dailyGreetLimit());
                }
                PlaywrightUtil.sleep(rest);
                greetsSinceBatchRest = 0;
            }
            tuckBrowserAway();
            return;
        }
        int seconds = ThreadLocalRandom.current().nextInt(10, 21);
        log.debug("点开详情后未投递，冷却 {} 秒", seconds);
        PlaywrightUtil.sleep(seconds);
        tuckBrowserAway();
    }

    /**
     * 每处理完一个岗位后的停顿。
     * <p>
     * 上一轮实测 7 分钟连刷 297 个岗位详情，直接把 Boss 风控触发了，
     * 后续关键词全部被弹到安全验证页。这里按 wait_time 降速：
     * 正常模式在 [wait_time, wait_time+15] 之间随机；
     * 调试模式固定用 wait_time。
     */
    private void pauseBetweenJobs() {
        int waitTime = resolveWaitTimeSeconds();
        int seconds;
        if (Boolean.TRUE.equals(config.getDebugger())) {
            seconds = waitTime;
        } else {
            int max = waitTime + 15;
            seconds = waitTime >= max ? waitTime
                    : ThreadLocalRandom.current().nextInt(waitTime, max + 1);
        }
        log.info("岗位间停顿 {} 秒（wait_time={}）", seconds, waitTime);
        tuckBrowserAway();
        PlaywrightUtil.sleep(seconds);
    }

    /** 把自动化 Chrome 收回任务栏，避免跳转/点卡片时抢你当前窗口的焦点。 */
    private void tuckBrowserAway() {
        try {
            playwrightManager.minimizeBrowserWindowOnPlaywrightThread();
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "收起浏览器窗口");
        }
    }

    private void stopIfAccountRestricted(String keyword) {
        if (riskStopped) {
            return;
        }
        String hint = readRestrictionHint();
        if (hint == null) {
            return;
        }
        if (isSecurityVerifyUrl(hint)) {
            String tip = "检测到 Boss 安全验证页，已停止本轮投递以避免继续触发风控：" + hint;
            riskStopped = true;
            log.warn("【{}】{}", keyword, tip);
            if (progressCallback != null) {
                progressCallback.accept(tip, 0, 0);
            }
            return;
        }
        riskStopped = true;
        log.error("【{}】检测到账号受限/操作频繁，立即停止：{}", keyword, hint);
        if (progressCallback != null) {
            progressCallback.accept("检测到账号受限或操作频繁，已停止投递，避免加重封禁：" + hint, 0, 0);
        }
    }

    private String readRestrictionHint() {
        try {
            String url = safeUrl();
            if (url != null && (url.contains("safe/verify") || url.contains("security") || url.contains("banned"))) {
                return url;
            }
            String text = page.locator("body").innerText(new Locator.InnerTextOptions().setTimeout(2_000));
            if (text == null || text.isBlank()) {
                return null;
            }
            String[] marks = {
                    "账号存在异常", "账号被限制", "功能已被限制", "操作过于频繁",
                    "操作太频繁", "请明天再来", "请明日再试", "暂时无法使用",
                    "行为异常", "访问行为异常", "休息一下明天再来", "今日沟通人数已达上限"
            };
            for (String mark : marks) {
                if (text.contains(mark)) {
                    return mark;
                }
            }
        } catch (Exception e) {
            throwIfBrowserSessionClosed(e, "检查账号限制状态");
        }
        return null;
    }

    /** 判断是否进入 Boss 的安全验证页；一旦进入，本轮立即停止，不继续操作页面。 */
    private static boolean isSecurityVerifyUrl(String url) {
        return BossPageState.isSecurityVerifyUrl(url);
    }

    private static String safePageUrl(Page page) {
        try {
            return page == null ? null : page.url();
        } catch (Exception e) {
            return null;
        }
    }


    private boolean isLoginRequired() {
        try {
            Locator buttonLocator = page.locator(LOGIN_BTNS);
            if (buttonLocator.count() > 0 && buttonLocator.textContent().contains("登录")) {
                return true;
            }
        } catch (Exception e) {
            try {
                page.locator(PAGE_HEADER).waitFor();
                Locator errorLoginLocator = page.locator(ERROR_PAGE_LOGIN);
                if (errorLoginLocator.count() > 0) {
                    errorLoginLocator.click();
                }
                return true;
            } catch (Exception ex) {
                log.info("没有出现403访问异常");
            }
            log.info("cookie有效，已登录...");
            return false;
        }
        return false;
    }

}
