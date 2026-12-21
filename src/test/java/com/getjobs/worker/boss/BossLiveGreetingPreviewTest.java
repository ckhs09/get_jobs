package com.getjobs.worker.boss;

import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BossService;
import com.getjobs.worker.manager.PlaywrightManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Live AI preview without Playwright or browser submission. Enabled only by environment flag. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named = "BOSS_LIVE_AI_PREVIEW", matches = "1")
class BossLiveGreetingPreviewTest {
    @Autowired
    private AiService aiService;
    @Autowired
    private BossService bossService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private PlaywrightManager playwrightManager;

    @Test
    void previewGreetingWithCurrentAiConfig() throws Exception {
        Boss boss = new Boss(bossService, aiService, mock(PlaywrightManager.class));
        boss.setConfig(bossService.loadBossConfig());
        Method generate = Boss.class.getDeclaredMethod("generateAiMessage",
                String.class, String.class, String.class, String.class);
        generate.setAccessible(true);
        Path report = Path.of("build/reports/live-greeting-preview.md");
        Files.createDirectories(report.getParent());
        StringBuilder content = new StringBuilder("# Live greeting preview\n\n");
        String ids = System.getenv().getOrDefault("BOSS_LIVE_PREVIEW_IDS", "2895,2879");
        for (String id : ids.split(",")) {
            if (id.isBlank()) continue;
            Map<String, Object> job = jdbcTemplate.queryForMap(
                    "SELECT company_name,job_name,job_description FROM boss_data WHERE id=?",
                    Long.parseLong(id.trim()));
            String company = String.valueOf(job.get("company_name"));
            String jobName = String.valueOf(job.get("job_name"));
            String jd = String.valueOf(job.get("job_description"));
            Object result = generate.invoke(boss, "AI应用工程师", company, jobName, jd);
            assertNotNull(result);

            Method messageMethod = result.getClass().getDeclaredMethod("message");
            Method errorMethod = result.getClass().getDeclaredMethod("error");
            messageMethod.setAccessible(true);
            errorMethod.setAccessible(true);
            String message = String.valueOf(messageMethod.invoke(result));
            String error = String.valueOf(errorMethod.invoke(result));
            assertTrue(message != null && !message.isBlank() && !"null".equals(message),
                    "preview failed: " + error);
            content.append("## ").append(company).append(" / ").append(jobName).append("\n\n")
                    .append("- 字数：").append(message.length()).append("\n")
                    .append("- 招呼语：").append(message).append("\n\n");
        }
        Files.writeString(report, content.toString());
    }
}
