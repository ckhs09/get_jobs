package com.getjobs.worker.boss;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;

import java.net.URI;
import java.util.Locale;
import java.util.Map;

/**
 * 判断当前页面是否仍可继续自动化。
 *
 * <p>{@code document.readyState=complete} 只说明浏览器停止加载了，并不代表
 * 页面可用。空白页、Chrome 崩溃页、断网页、验证码页和登录页同样可能返回
 * complete。因此这里同时检查 URL、页面文本和当前业务阶段要求的 DOM 内容。</p>
 */
final class BossPageState {
    private static final double PROBE_TIMEOUT_MS = 3_000;

    enum Stage {
        GENERIC_BOSS("BOSS 页面"),
        JOB_LIST("岗位列表"),
        JOB_DETAIL("岗位详情"),
        CHAT("聊天页");

        private final String label;

        Stage(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    enum Status {
        VALID,
        BLANK,
        BROWSER_ERROR,
        NETWORK_ERROR,
        SECURITY_VERIFY,
        LOGIN_REQUIRED,
        UNEXPECTED_SITE,
        NOT_READY,
        EXPECTED_CONTENT_MISSING
    }

    record Snapshot(
            String url,
            String title,
            String bodyText,
            String readyState,
            boolean jobListPresent,
            boolean jobEmptyStatePresent,
            boolean jobDetailPresent,
            boolean chatInputPresent
    ) {
        Snapshot {
            url = safe(url);
            title = safe(title);
            bodyText = safe(bodyText);
            readyState = safe(readyState).toLowerCase(Locale.ROOT);
        }

        private static String safe(String value) {
            return value == null ? "" : value;
        }
    }

    private BossPageState() {
    }

    static Snapshot inspect(Page page) {
        Object value = page.locator("html").evaluate("""
                () => {
                  const body = document.body;
                  const text = ((body && body.innerText) || '').trim();
                  return {
                    url: location.href || '',
                    title: document.title || '',
                    bodyText: text.slice(0, 4000),
                    readyState: document.readyState || '',
                    jobListPresent: !!document.querySelector(
                      'ul.rec-job-list, ul.job-list-box, .job-list-box, .search-job-result, ' +
                      'li.job-card-box, li.job-card-wrapper'
                    ),
                    jobEmptyStatePresent: !!document.querySelector(
                      '.job-empty-wrapper, .empty-wrapper, .job-list-empty, .search-empty, .no-data'
                    ),
                    jobDetailPresent: !!document.querySelector(
                      '.job-detail-box, .job-sec-text, .info-primary, .job-banner, ' +
                      'a.btn-startchat, a.op-btn-chat'
                    ),
                    chatInputPresent: !!document.querySelector(
                      "div#chat-input.chat-input[contenteditable='true'], textarea.input-area"
                    )
                  };
                }
                """, null, new Locator.EvaluateOptions().setTimeout(PROBE_TIMEOUT_MS));
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalStateException("页面健康检查返回了无法识别的数据: " + value);
        }
        return new Snapshot(
                stringValue(map.get("url")),
                stringValue(map.get("title")),
                stringValue(map.get("bodyText")),
                stringValue(map.get("readyState")),
                booleanValue(map.get("jobListPresent")),
                booleanValue(map.get("jobEmptyStatePresent")),
                booleanValue(map.get("jobDetailPresent")),
                booleanValue(map.get("chatInputPresent"))
        );
    }

    /**
     * Playwright 在 locator 等待页面期间遇到尚未完成的导航时，会一直绑定到
     * 该导航上。此时页面可能已经正常显示，只是 BOSS 自己又发起了一次跳转。
     * 用当前 URL 构造一个“加载中”快照，仍可识别空白页、错误页、验证码、
     * 登录页和离开 BOSS 等真正的致命状态。
     */
    static Snapshot navigationInProgress(String url) {
        return new Snapshot(url, "", "", "loading", false, false, false, false);
    }

    static boolean isNavigationInProgressTimeout(Throwable error) {
        while (error != null) {
            String message = error.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase(Locale.ROOT);
                if (normalized.contains("navigation to finish")
                        || normalized.contains("waiting for navigation")) {
                    return true;
                }
            }
            error = error.getCause();
        }
        return false;
    }

    static Status classify(Stage stage, Snapshot snapshot) {
        String url = snapshot.url().trim();
        String normalizedUrl = url.toLowerCase(Locale.ROOT);
        String title = snapshot.title().toLowerCase(Locale.ROOT);
        String body = snapshot.bodyText().toLowerCase(Locale.ROOT);
        String evidence = title + "\n" + body;

        if (url.isEmpty()
                || normalizedUrl.equals("about:blank")
                || normalizedUrl.startsWith("chrome://newtab")
                || normalizedUrl.startsWith("chrome://new-tab-page")
                || normalizedUrl.startsWith("edge://newtab")) {
            return Status.BLANK;
        }
        if (normalizedUrl.startsWith("chrome-error://chromewebdata")) {
            return Status.BROWSER_ERROR;
        }
        if (isSecurityVerifyUrl(url) || containsAny(evidence, SECURITY_MARKERS)) {
            return Status.SECURITY_VERIFY;
        }
        if (containsAny(evidence, BROWSER_ERROR_MARKERS)) {
            return Status.BROWSER_ERROR;
        }
        if (containsAny(evidence, NETWORK_ERROR_MARKERS) || normalizedUrl.startsWith("chrome://network-error")) {
            return Status.NETWORK_ERROR;
        }
        if (isLoginUrl(normalizedUrl)) {
            return Status.LOGIN_REQUIRED;
        }
        if (!isBossUrl(url)) {
            return Status.UNEXPECTED_SITE;
        }
        if (!isReady(snapshot.readyState())) {
            return Status.NOT_READY;
        }
        if (snapshot.bodyText().isBlank()) {
            // BOSS 是单页应用，地址没有变化时页面正文可能短暂为空。
            // 这不是 about:blank/浏览器错误页，交给原有业务等待继续处理。
            return Status.NOT_READY;
        }

        boolean expectedContent = switch (stage) {
            case GENERIC_BOSS -> true;
            case JOB_LIST -> snapshot.jobListPresent()
                    || snapshot.jobEmptyStatePresent()
                    || containsAny(body, EMPTY_RESULT_MARKERS);
            case JOB_DETAIL -> snapshot.jobDetailPresent();
            case CHAT -> snapshot.chatInputPresent();
        };
        return expectedContent ? Status.VALID : Status.EXPECTED_CONTENT_MISSING;
    }

    static String fatalMessage(Stage stage, Status status, Snapshot snapshot) {
        String reason = switch (status) {
            case BLANK -> "页面变成了空白页";
            case BROWSER_ERROR -> "Chrome 页面已经崩溃或显示浏览器错误页";
            case NETWORK_ERROR -> "页面网络加载失败";
            case SECURITY_VERIFY -> "BOSS 跳转到了安全验证页";
            case LOGIN_REQUIRED -> "BOSS 登录状态已失效";
            case UNEXPECTED_SITE -> "浏览器离开了 BOSS 网站";
            case NOT_READY -> "页面等待后仍未完成加载";
            case EXPECTED_CONTENT_MISSING -> "页面缺少" + stage.label() + "所需内容";
            case VALID -> "";
        };
        String url = snapshot.url().isBlank() ? "(空)" : snapshot.url();
        if (url.length() > 180) {
            url = url.substring(0, 180) + "...";
        }
        return reason + "（URL: " + url + "）。本次投递已终止，不会继续处理后续关键词；"
                + "请检查浏览器和 BOSS 页面后重新点击开始投递";
    }

    static boolean isFatal(Status status) {
        return switch (status) {
            case BLANK, BROWSER_ERROR, NETWORK_ERROR, SECURITY_VERIFY,
                    LOGIN_REQUIRED, UNEXPECTED_SITE -> true;
            case VALID, NOT_READY, EXPECTED_CONTENT_MISSING -> false;
        };
    }

    static boolean isSecurityVerifyUrl(String url) {
        if (url == null) {
            return false;
        }
        String normalized = url.toLowerCase(Locale.ROOT);
        return normalized.contains("/web/user/safe/verify-slider")
                || normalized.contains("/web/passport/zp/verify")
                || normalized.contains("/web/passport/zp/security")
                || normalized.contains("security-check")
                || normalized.contains("_security_check")
                || normalized.contains("security_check");
    }

    private static boolean isLoginUrl(String url) {
        return url.contains("passport/zp/login")
                || url.contains("login.html")
                || (url.contains("/web/user/") && url.contains("login"));
    }

    private static boolean isBossUrl(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null || host.isBlank()) {
                return false;
            }
            String normalized = host.toLowerCase(Locale.ROOT);
            return normalized.equals("zhipin.com") || normalized.endsWith(".zhipin.com");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isReady(String readyState) {
        return "interactive".equals(readyState) || "complete".equals(readyState);
    }

    private static boolean containsAny(String text, String[] markers) {
        for (String marker : markers) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static boolean booleanValue(Object value) {
        return value instanceof Boolean bool && bool;
    }

    private static final String[] SECURITY_MARKERS = {
            "请完成安全验证", "拖动滑块", "请按顺序点击", "访问过于频繁",
            "当前访问环境异常", "行为异常", "security verification"
    };

    private static final String[] BROWSER_ERROR_MARKERS = {
            "此页面已崩溃", "页面已崩溃", "aw, snap", "out of memory",
            "status_breakpoint", "chrome-error://"
    };

    private static final String[] NETWORK_ERROR_MARKERS = {
            "无法访问此网站", "网页无法正常运作", "网络连接已中断", "网络错误",
            "连接已重置", "连接超时", "err_connection", "err_name_not_resolved",
            "err_timed_out", "err_internet_disconnected", "this site can't be reached"
    };

    private static final String[] EMPTY_RESULT_MARKERS = {
            "没有找到相关职位", "暂无相关职位", "暂无职位", "换个关键词试试",
            "没有符合条件", "未找到相关职位"
    };
}
