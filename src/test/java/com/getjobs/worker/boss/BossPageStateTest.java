package com.getjobs.worker.boss;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BossPageStateTest {

    @Test
    void blankAndBrowserErrorPagesAreNotTreatedAsReady() {
        assertEquals(BossPageState.Status.BLANK,
                classify(BossPageState.Stage.JOB_LIST, "about:blank", "about:blank", "", "", false));
        assertEquals(BossPageState.Status.BROWSER_ERROR,
                classify(BossPageState.Stage.JOB_LIST, "chrome-error://chromewebdata/",
                        "chrome-error://chromewebdata/", "", "", false));
    }

    @Test
    void completedButUnusablePagesAreFatal() {
        assertEquals(BossPageState.Status.NETWORK_ERROR,
                classify(BossPageState.Stage.JOB_LIST,
                        "https://www.zhipin.com/web/geek/jobs",
                        "无法访问此网站",
                        "ERR_TIMED_OUT",
                        "BOSS",
                        false));
        assertEquals(BossPageState.Status.SECURITY_VERIFY,
                classify(BossPageState.Stage.JOB_LIST,
                        "https://www.zhipin.com/web/user/safe/verify-slider",
                        "安全验证",
                        "",
                        "请完成安全验证",
                        false));
        assertEquals(BossPageState.Status.LOGIN_REQUIRED,
                classify(BossPageState.Stage.GENERIC_BOSS,
                        "https://www.zhipin.com/web/passport/zp/login",
                        "登录",
                        "",
                        "登录后继续",
                        true));
        assertEquals(BossPageState.Status.UNEXPECTED_SITE,
                classify(BossPageState.Stage.GENERIC_BOSS,
                        "https://example.com/",
                        "Other site",
                        "",
                        "unrelated content",
                        true));
    }

    @Test
    void eachStageRequiresItsOwnBusinessContent() {
        assertEquals(BossPageState.Status.EXPECTED_CONTENT_MISSING,
                classify(BossPageState.Stage.JOB_LIST,
                        "https://www.zhipin.com/web/geek/jobs",
                        "BOSS直聘",
                        "",
                        "页面已加载，但没有岗位列表",
                        false));
        assertEquals(BossPageState.Status.EXPECTED_CONTENT_MISSING,
                classify(BossPageState.Stage.JOB_DETAIL,
                        "https://www.zhipin.com/job_detail/test.html",
                        "BOSS直聘",
                        "",
                        "页面已加载，但没有详情内容",
                        false));
        assertEquals(BossPageState.Status.EXPECTED_CONTENT_MISSING,
                classify(BossPageState.Stage.CHAT,
                        "https://www.zhipin.com/web/geek/chat",
                        "BOSS直聘",
                        "",
                        "页面已加载，但没有聊天输入框",
                        false));
    }

    @Test
    void validBusinessPagesPass() {
        BossPageState.Snapshot list = snapshot(
                "https://www.zhipin.com/web/geek/jobs",
                "BOSS直聘",
                "AI 应用工程师 15-25K",
                true,
                false,
                false,
                false);
        assertEquals(BossPageState.Status.VALID, BossPageState.classify(BossPageState.Stage.JOB_LIST, list));
        assertFalse(BossPageState.isFatal(BossPageState.Status.VALID));

        BossPageState.Snapshot empty = snapshot(
                "https://www.zhipin.com/web/geek/jobs",
                "BOSS直聘",
                "没有找到相关职位",
                false,
                false,
                false,
                false);
        assertEquals(BossPageState.Status.VALID, BossPageState.classify(BossPageState.Stage.JOB_LIST, empty));

        BossPageState.Snapshot detail = snapshot(
                "https://www.zhipin.com/job_detail/test.html",
                "BOSS直聘",
                "岗位详情",
                false,
                false,
                true,
                false);
        assertEquals(BossPageState.Status.VALID, BossPageState.classify(BossPageState.Stage.JOB_DETAIL, detail));

        BossPageState.Snapshot chat = snapshot(
                "https://www.zhipin.com/web/geek/chat",
                "BOSS直聘",
                "聊天",
                false,
                false,
                false,
                true);
        assertEquals(BossPageState.Status.VALID, BossPageState.classify(BossPageState.Stage.CHAT, chat));
        assertTrue(BossPageState.isFatal(BossPageState.Status.NETWORK_ERROR));
    }

    @Test
    void loadingAndBodylessBossPagesRemainRecoverable() {
        BossPageState.Snapshot loading = new BossPageState.Snapshot(
                "https://www.zhipin.com/web/geek/jobs",
                "BOSS直聘",
                "岗位列表",
                "loading",
                true,
                false,
                false,
                false);
        assertEquals(BossPageState.Status.NOT_READY,
                BossPageState.classify(BossPageState.Stage.JOB_LIST, loading));
        assertFalse(BossPageState.isFatal(BossPageState.Status.NOT_READY));

        assertEquals(BossPageState.Status.NOT_READY,
                classify(BossPageState.Stage.GENERIC_BOSS,
                        "https://www.zhipin.com/",
                        "BOSS直聘",
                        "",
                        "",
                        true));
        assertFalse(BossPageState.isFatal(BossPageState.Status.EXPECTED_CONTENT_MISSING));
    }

    @Test
    void navigationInProgressSnapshotDoesNotMakeUnsafePagesRecoverable() {
        BossPageState.Snapshot bossHome = BossPageState.navigationInProgress(
                "https://www.zhipin.com/guangzhou/?seoRefer=index");
        assertEquals(BossPageState.Status.NOT_READY,
                BossPageState.classify(BossPageState.Stage.GENERIC_BOSS, bossHome));
        assertFalse(BossPageState.isFatal(BossPageState.Status.NOT_READY));

        BossPageState.Snapshot verify = BossPageState.navigationInProgress(
                "https://www.zhipin.com/web/user/safe/verify-slider");
        assertEquals(BossPageState.Status.SECURITY_VERIFY,
                BossPageState.classify(BossPageState.Stage.JOB_LIST, verify));
        assertTrue(BossPageState.isFatal(BossPageState.Status.SECURITY_VERIFY));

        BossPageState.Snapshot closed = BossPageState.navigationInProgress("about:blank");
        assertEquals(BossPageState.Status.BLANK,
                BossPageState.classify(BossPageState.Stage.JOB_LIST, closed));
        assertTrue(BossPageState.isFatal(BossPageState.Status.BLANK));
    }

    @Test
    void onlyExplicitEnvironmentFailuresStopTheWholeRun() {
        for (BossPageState.Status status : new BossPageState.Status[]{
                BossPageState.Status.BLANK,
                BossPageState.Status.BROWSER_ERROR,
                BossPageState.Status.NETWORK_ERROR,
                BossPageState.Status.SECURITY_VERIFY,
                BossPageState.Status.LOGIN_REQUIRED,
                BossPageState.Status.UNEXPECTED_SITE
        }) {
            assertTrue(BossPageState.isFatal(status), "应终止整轮: " + status);
        }
        for (BossPageState.Status status : new BossPageState.Status[]{
                BossPageState.Status.VALID,
                BossPageState.Status.NOT_READY,
                BossPageState.Status.EXPECTED_CONTENT_MISSING
        }) {
            assertFalse(BossPageState.isFatal(status), "不应终止整轮: " + status);
        }
    }

    @Test
    void fatalMessageExplainsThatTheWholeRunMustStop() {
        BossPageState.Snapshot snapshot = snapshot(
                "https://www.zhipin.com/web/geek/jobs",
                "无法访问此网站",
                "ERR_CONNECTION_RESET",
                false,
                false,
                false,
                false);
        BossPageState.Status status = BossPageState.classify(BossPageState.Stage.JOB_LIST, snapshot);
        String message = BossPageState.fatalMessage(BossPageState.Stage.JOB_LIST, status, snapshot);
        assertTrue(message.contains("本次投递已终止"));
        assertTrue(message.contains("不会继续处理后续关键词"));
    }

    private static BossPageState.Status classify(
            BossPageState.Stage stage,
            String url,
            String title,
            String body,
            String visibleText,
            boolean jobListPresent) {
        String combinedBody = visibleText == null || visibleText.isBlank() ? body : visibleText;
        return BossPageState.classify(stage, new BossPageState.Snapshot(
                url,
                title,
                combinedBody,
                "complete",
                jobListPresent,
                false,
                false,
                false));
    }

    private static BossPageState.Snapshot snapshot(
            String url,
            String title,
            String body,
            boolean jobListPresent,
            boolean emptyStatePresent,
            boolean detailPresent,
            boolean chatInputPresent) {
        return new BossPageState.Snapshot(
                url,
                title,
                body,
                "complete",
                jobListPresent,
                emptyStatePresent,
                detailPresent,
                chatInputPresent);
    }
}
