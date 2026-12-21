package com.getjobs.worker.boss;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.getjobs.application.service.BossService;
import com.getjobs.application.service.AiService;
import com.getjobs.worker.manager.PlaywrightManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;

class BossGreetingTest {

    @Test
    void parsesStructuredMatchEvidence() throws Exception {
        String raw = new JSONObject()
                .put("match", true)
                .put("requirement", "Agent工作流编排")
                .put("evidence", "LangGraph五节点知识库")
                .put("reason", "Agent项目经验匹配")
                .toString();

        Boss.AiMatchResult result = Boss.parseMatchResult(raw);

        assertNotNull(result);
        assertTrue(result.completed());
        assertTrue(result.matched());
        assertEquals("Agent工作流编排", result.requirement());
        assertEquals("LangGraph五节点知识库", result.evidence());
    }

    @Test
    void parsesMultipleRequirementEvidencePairs() throws Exception {
        String raw = new JSONObject()
                .put("match", true)
                .put("reason", "三项能力匹配")
                .put("matched_capabilities", new org.json.JSONArray()
                        .put(new JSONObject().put("requirement", "负责RAG优化")
                                .put("evidence", "搭建五节点条件路由工作流")
                                .put("strength", "high"))
                        .put(new JSONObject().put("requirement", "负责效果评测")
                                .put("evidence", "自建120条评测集，准确率提升20%")
                                .put("strength", "high"))
                        .put(new JSONObject().put("requirement", "对接内部系统")
                                .put("evidence", "使用FastAPI实现异步任务和失败重试")
                                .put("strength", "medium")))
                .toString();

        Boss.AiMatchResult result = Boss.parseMatchResult(raw);

        assertNotNull(result);
        assertEquals(3, result.points().size());
        assertEquals("负责RAG优化", result.points().get(0).requirement());
        assertEquals("自建120条评测集，准确率提升20%", result.points().get(1).evidence());
    }

    @Test
    void rejectsLegacyBooleanOrGreetingOnlyResponse() {
        assertNull(Boss.parseMatchResult("true"));
        assertNull(Boss.parseMatchResult("您好，我对这个岗位很感兴趣。"));
    }

    @Test
    void rejectsTemplateAndKeywordStuffedGreetings() {
        assertFalse(Boss.isGreetingQualityAcceptable(
                "您好，我对这个AI岗位很感兴趣，具备Agent/RAG和后端经验，希望进一步沟通？"));
        assertFalse(Boss.isGreetingQualityAcceptable(
                "我用LangChain、LangGraph、RAG、FastAPI和Agent做过项目，团队做什么？"));
        assertTrue(Boss.isGreetingQualityAcceptable(
                "我在医疗知识库项目里做过五节点流程，主要处理检索召回和任务拆解。团队当前更关注落地还是评测？"));
        assertTrue(Boss.isGreetingQualityAcceptable(
                "用LangGraph搭了五节点条件路由工作流，召回加入关键词加权后命中率明显提升。"
                        + "你们现在RAG链路更偏固定检索还是条件路由？"));
        assertFalse(Boss.isGreetingQualityAcceptable(
                "您好，我非常希望加入团队并进一步了解这个岗位的具体情况和发展空间，"
                        + "也希望了解团队接下来的重点安排。请问团队下一步主要关注什么方向？"));
    }

    @Test
    void listGreetingRequiresTwoDistinctVerifiedMatches() throws Exception {
        Boss.MatchedPoint tooling = new Boss.MatchedPoint(
                "开发Agent/RAG工程底座：集成LangChain/LlamaIndex等框架，构建可扩展的插件执行环境",
                "将解析和分类能力封装为标准可调度工具，实现“正文修订 / 补充实验”双路径智能路由；通过 Few-shot 优化疑难场景，难例子集准确率从 60% 提升至 90%。",
                "high");
        Boss.MatchedPoint deployment = new Boss.MatchedPoint(
                "构建模型部署流水线，实现量化压缩、动态批处理等推理加速方案",
                "合并 LoRA 后用 vLLM 部署为 OpenAI 兼容服务，通过量化与 batch 策略处理 OOM、并发和启动问题。",
                "high");
        String greeting = "您好，我把论文解析和分类封装成可调度工具，做双路径路由，"
                + "并用 Few-shot 把难例准确率从60%提到90%；也合并过 LoRA、"
                + "用 vLLM 处理量化和 batch 部署。看到岗位既要搭 Agent/RAG 工程底座，"
                + "又涉及推理加速，想进一步聊。";
        String onePair = new JSONObject()
                .put("greeting", greeting)
                .put("used_matches", new JSONArray().put(new JSONObject()
                        .put("evidence_quote", "将解析和分类能力封装为标准可调度工具")
                        .put("requirement_quote", "构建可扩展的插件执行环境")))
                .toString();
        Boss.GreetingValidationResult rejected = Boss.parseGroundedGreeting(
                onePair, List.of(tooling, deployment), true);
        assertFalse(rejected.accepted());
        assertTrue(rejected.reason().contains("至少需要 2 组"));

        String twoPairs = new JSONObject()
                .put("greeting", greeting)
                .put("used_matches", new JSONArray()
                        .put(new JSONObject()
                                .put("evidence_quote", "将解析和分类能力封装为标准可调度工具")
                                .put("requirement_quote", "构建可扩展的插件执行环境"))
                        .put(new JSONObject()
                                .put("evidence_quote", "合并 LoRA 后用 vLLM 部署为 OpenAI 兼容服务")
                                .put("requirement_quote", "实现量化压缩、动态批处理等推理加速方案")))
                .toString();
        Boss.GreetingValidationResult accepted = Boss.parseGroundedGreeting(
                twoPairs, List.of(tooling, deployment), true);
        assertTrue(accepted.accepted(), accepted.reason());
        assertTrue(accepted.reason().contains("覆盖 2 组"));
    }

    @Test
    void acceptsGreetingOnlyWhenItQuotesRequirementAndResumeEvidence() throws Exception {
        String requirement = "负责RAG检索与Agent工作流";
        String evidence = "参与医疗语音病历项目，使用LangGraph搭建五节点工作流";
        String greeting = "我在医疗语音病历项目里用LangGraph搭了五节点工作流，"
                + "重点处理检索召回和条件路由。团队现在更看重落地还是效果评测？";
        String raw = new JSONObject()
                .put("greeting", greeting)
                .put("used_evidence_quote", "医疗语音病历项目")
                .put("used_requirement_quote", "Agent工作流")
                .toString();

        Boss.GreetingValidationResult result =
                Boss.parseGroundedGreeting(raw, requirement, evidence);
        assertTrue(result.accepted());
        assertEquals(greeting, result.greeting());
        assertEquals("严格校验通过，覆盖 1 组", result.reason());
        assertTrue(Boss.isGreetingGrounded(greeting, evidence,
                "医疗语音病历项目", requirement, "Agent工作流"));
    }

    @Test
    void reportsWhyGreetingValidationFailed() throws Exception {
        String requirement = "负责五节点工作流与Agent应用";
        String evidence = "参与医疗语音病历项目，使用LangGraph搭建五节点工作流";
        String greeting = "项目。";
        String raw = new JSONObject()
                .put("greeting", greeting)
                .put("used_evidence_quote", "医疗语音病历项目")
                .put("used_requirement_quote", "五节点工作流")
                .toString();

        Boss.GreetingValidationResult result =
                Boss.parseGroundedGreeting(raw, requirement, evidence);

        assertFalse(result.accepted());
        assertNull(result.greeting());
        assertTrue(result.reason().contains("过短"));
        assertEquals(greeting.length(), result.greetingLength());
        assertTrue(result.evidenceQuoteInSource());
        assertFalse(result.evidenceQuoteInGreeting());
        assertTrue(result.requirementQuoteInJd());
        assertFalse(result.requirementQuoteInGreeting());
    }

    @Test
    void lenientFallbackAcceptsSlightLengthCommasAndParaphraseDrift() throws Exception {
        String requirement = "负责RAG检索、五节点工作流与Agent应用";
        String evidence = "参与医疗语音病历项目，使用LangGraph搭建五节点工作流";
        String greeting = "我在医疗语音病历项目里用LangGraph搭建五节点工作流，"
                + "处理检索召回，加入关键词加权，记录失败重试，最后交付到客户现场。"
                + "团队更看重落地还是效果评测。";
        String raw = new JSONObject()
                .put("greeting", greeting)
                .put("used_evidence_quote", "医疗语音病历系统")
                .put("used_requirement_quote", "五节点工作流")
                .toString();

        Boss.GreetingValidationResult strict =
                Boss.parseGroundedGreeting(raw, requirement, evidence);
        Boss.GreetingValidationResult lenient =
                Boss.parseGroundedGreeting(raw, requirement, evidence, true);

        assertFalse(strict.accepted());
        assertTrue(strict.reason().contains("证据"));
        assertFalse(strict.evidenceQuoteInSource());
        assertTrue(lenient.accepted(), lenient.reason());
        assertTrue(lenient.lenient());
        assertTrue(lenient.greeting().endsWith("。"));
        assertFalse(lenient.evidenceQuoteInSource());
        assertTrue(lenient.requirementQuoteInGreeting());
    }

    @Test
    void punctuationCommaCountAndMultipleTechTermsAreNotHardRejections() {
        assertTrue(Boss.isGreetingQualityAcceptable(
                "我在医疗项目里搭了一套检索流程，处理召回，加入重排，补充日志，记录失败重试。"
                        + "团队更关注效果还是稳定性。"));
        assertTrue(Boss.isGreetingQualityAcceptable(
                "我用LangChain、LangGraph、RAG和FastAPI搭了检索流程，召回率提升后交付团队使用。"
                        + "团队更关注效果还是稳定性？"));
    }

    @Test
    void lenientFallbackStillRejectsInventedEvidence() throws Exception {
        String requirement = "负责Agent应用落地";
        String evidence = "参与医疗语音病历项目，使用LangGraph搭建五节点工作流";
        String greeting = "我在千万级并发推荐平台负责检索和模型服务，"
                + "完成灰度发布与稳定性治理，团队更看重落地还是效果评测？";
        String raw = new JSONObject()
                .put("greeting", greeting)
                .put("used_evidence_quote", "医疗语音病历项目")
                .put("used_requirement_quote", "Agent应用落地")
                .toString();

        Boss.GreetingValidationResult result =
                Boss.parseGroundedGreeting(raw, requirement, evidence, true);

        assertFalse(result.accepted());
        assertTrue(result.reason().contains("证据"));
    }

    @Test
    void lenientFallbackDoesNotAcceptSingleSharedTechWord() throws Exception {
        String requirement = "负责RAG检索与Agent工作流";
        String evidence = "参与医疗语音病历项目，使用LangGraph搭建五节点工作流";
        String greeting = "我之前用LangGraph做过一些开发，也处理过检索相关的工作，"
                + "对岗位内容比较感兴趣。";
        String raw = new JSONObject()
                .put("greeting", greeting)
                .put("used_evidence_quote", "LangGraph")
                .put("used_requirement_quote", "RAG检索")
                .toString();

        Boss.GreetingValidationResult result =
                Boss.parseGroundedGreeting(raw, requirement, evidence, true);

        assertFalse(result.accepted());
        assertTrue(result.reason().contains("证据"));
    }

    @Test
    void lenientFallbackDoesNotAcceptSingleSharedRequirementWord() throws Exception {
        String requirement = "负责Agent编排";
        String evidence = "基于LangGraph搭建五节点条件路由工作流";
        String greeting = "我用LangGraph搭过五节点条件路由工作流，也用Agent处理过流程，效果不错。";
        String raw = new JSONObject()
                .put("greeting", greeting)
                .put("used_evidence_quote", "五节点条件路由工作流")
                .put("used_requirement_quote", "Kubernetes部署")
                .toString();

        Boss.GreetingValidationResult result =
                Boss.parseGroundedGreeting(raw, requirement, evidence, true);

        assertFalse(result.accepted());
        assertTrue(result.reason().contains("岗位要求"));
    }

    @Test
    void acceptsCandidateToneForRealJobStyleAndRejectsStrictParaphrase() throws Exception {
        String requirement = "基于公司⼤模型底座，负责AI Agent方案设计与开发，包含知识库搭建、RAG 优化、工具编排，对接内部 API、数据库及业务系统";
        String evidence = "基于 LangGraph 搭建五节点条件路由工作流，摒弃固定检索链路。";
        String greeting = "我用LangGraph搭过五节点条件路由工作流，替代固定检索链路。"
                + "想了解这个岗位目前更偏知识库与RAG优化，还是工具编排对接内部系统？";
        String raw = new JSONObject()
                .put("greeting", greeting)
                .put("used_evidence_quote", "基于 LangGraph 搭建五节点条件路由工作流，摒弃固定检索链路")
                .put("used_requirement_quote", requirement)
                .toString();

        Boss.GreetingValidationResult strict =
                Boss.parseGroundedGreeting(raw, requirement, evidence);
        Boss.GreetingValidationResult lenient =
                Boss.parseGroundedGreeting(raw, requirement, evidence, true);

        assertFalse(strict.accepted());
        assertTrue(strict.reason().contains("证据"));
        assertTrue(lenient.accepted(), lenient.reason());
        assertEquals(greeting, lenient.greeting());
        assertFalse(lenient.greeting().contains("你们现在卡在"));
    }
    @Test
    void reportsMalformedGreetingJson() {
        Boss.GreetingValidationResult result =
                Boss.parseGroundedGreeting("不是 JSON", "负责Agent应用", "参与医疗项目");

        assertFalse(result.accepted());
        assertTrue(result.reason().contains("JSON"));
    }

    @Test
    void usesLenientValidationOnFirstResponseWithoutExtraAiCalls() throws Exception {
        String requirement = "负责RAG检索、五节点工作流与Agent应用";
        String evidence = "参与医疗语音病历项目，使用LangGraph搭建五节点工作流";
        String greeting = "我用LangGraph搭了医疗语音病历的五节点工作流，"
                + "把检索召回和条件路由都跑通，想了解团队更关注落地还是效果评测。";
        String raw = new JSONObject()
                .put("greeting", greeting)
                .put("used_evidence_quote", "医疗语音病历项目")
                .put("used_requirement_quote", "五节点工作流")
                .toString();

        AiService aiService = mock(AiService.class);
        when(aiService.sendRequest(anyString(), anyInt())).thenReturn(raw);
        Boss boss = new Boss(mock(BossService.class), aiService,
                mock(PlaywrightManager.class));
        java.lang.reflect.Method method = Boss.class.getDeclaredMethod(
                "requestGreeting", String.class, String.class, String.class, String.class);
        method.setAccessible(true);

        String result = (String) method.invoke(boss, "prompt", "job", requirement, evidence);

        assertEquals(greeting, result);
        verify(aiService, times(1)).sendRequest(anyString(), anyInt());
    }

    @Test
    void rejectsGenericTruncatedAndInventedEvidence() throws Exception {
        String requirement = "负责RAG检索与Agent工作流";
        String evidence = "参与医疗语音病历项目，使用LangGraph搭建五节点工作流";
        String generic = "您好，我参与过相关项目，也做过一些开发。团队目前最看重哪部分工作？";
        String truncated = "您好，我参与过LangCha做过的项目，团队目前最看重哪部分工作？";

        assertFalse(Boss.isGreetingQualityAcceptable(generic));
        assertFalse(Boss.isGreetingGrounded(generic, evidence,
                "相关项目", requirement, "工作"));
        assertFalse(Boss.isGreetingGrounded(truncated, evidence,
                "LangCha", requirement, "Agent"));
        assertTrue(Boss.isVerbatimFragment(evidence, "五节点工作流", 3));
        assertFalse(Boss.isVerbatimFragment(evidence, "千万级并发平台", 3));
    }

    @Test
    void greetingPromptUsesNaturalWriterBriefAndRealJobContext() {
        String prompt = Boss.buildGreetingPrompt(
                "马卡鲁科技", "AI应用工程师",
                "负责把AI Demo交付到客户现场，并排查部署问题。",
                java.util.List.of(new Boss.MatchedPoint(
                        "负责把AI Demo交付到客户现场", "参与医疗语音病历项目", "high")),
                java.util.List.of(),
                "您好，希望进一步沟通。");

        assertTrue(prompt.contains("你在替一名正在找工作的求职者"));
        assertTrue(prompt.contains("不要扮演招聘顾问"));
        assertTrue(prompt.contains("选择 2-3 组"));
        assertTrue(prompt.contains("used_matches"));
        assertTrue(prompt.contains("像真做过事的人聊天"));
        assertTrue(prompt.contains("岗位每天要做什么"));
        assertTrue(prompt.contains("马卡鲁科技"));
        assertTrue(prompt.contains("客户现场"));
        assertTrue(prompt.contains("45-70字"));
    }

    @Test
    void greetingPromptUsesMultipleVerifiedPairsAndRecentOpeningGuard() {
        String prompt = Boss.buildGreetingPrompt(
                "示例公司", "AI应用工程师", "负责RAG、Agent编排和效果评测。",
                java.util.List.of(
                        new Boss.MatchedPoint("负责RAG优化",
                                "搭建五节点条件路由工作流", "high"),
                        new Boss.MatchedPoint("负责效果评测",
                                "自建120条评测集，准确率提升20%", "high"),
                        new Boss.MatchedPoint("对接内部系统",
                                "使用FastAPI实现异步任务和失败重试", "medium")),
                java.util.List.of("我用LangGraph搭过五节点"),
                "您好，希望进一步沟通。");

        assertTrue(prompt.contains("选择 2-3 组"));
        assertTrue(prompt.contains("evidence_quote"));
        assertTrue(prompt.contains("1. 岗位要求：负责RAG优化"));
        assertTrue(prompt.contains("2. 岗位要求：负责效果评测"));
        assertTrue(prompt.contains("最近使用过的招呼语开头"));
        assertTrue(prompt.contains("我用LangGraph搭过五节点"));
    }

    @Test
    void greetingSendConfirmationRequiresNewMessageText() {
        String greeting = "我用LangGraph搭过五节点条件路由工作流，想了解岗位更偏哪部分落地。";

        assertTrue(Boss.confirmsGreetingSent(
                "HR：方便发简历吗", 1,
                "HR：方便发简历吗\n我：" + greeting, 2, greeting));
        assertTrue(Boss.confirmsGreetingSent(
                "", 0,
                "我：" + greeting, 1, greeting));
        assertFalse(Boss.confirmsGreetingSent(
                "HR：方便发简历吗", 1,
                "HR：方便发简历吗", 1, greeting));
        assertFalse(Boss.confirmsGreetingSent(
                "HR：方便发简历吗", 1,
                "HR：方便发简历吗\n我：另一条完全不同的消息", 2, greeting));
        assertFalse(Boss.confirmsGreetingSent(
                "我：" + greeting, 1,
                "我：" + greeting + "\nHR：收到", 2, greeting));
    }

    @Test
    void addsGreetingAuditColumnsToExistingDatabase() throws Exception {
        Path dbPath = Files.createTempFile("boss-greeting-", ".db");
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + dbPath.toAbsolutePath().toString().replace('\\', '/'));
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("CREATE TABLE boss_data ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, encrypt_id TEXT, encrypt_user_id TEXT)");
        }

        BossService service = new BossService(
                mock(com.getjobs.application.mapper.BossOptionMapper.class),
                mock(com.getjobs.application.mapper.BossIndustryMapper.class),
                mock(com.getjobs.application.mapper.BossConfigMapper.class),
                mock(com.getjobs.application.mapper.BlacklistMapper.class),
                mock(com.getjobs.application.mapper.BossJobDataMapper.class),
                dataSource);
        service.ensureBossDataColumnOrder();

        Set<String> columns = new HashSet<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.createStatement().executeQuery("PRAGMA table_info('boss_data')")) {
            while (rows.next()) columns.add(rows.getString("name"));
        }
        assertTrue(columns.contains("greeting_text"));
        assertTrue(columns.contains("greeting_source"));
        assertTrue(columns.contains("ai_audit"));
        Files.deleteIfExists(dbPath);
    }
}
