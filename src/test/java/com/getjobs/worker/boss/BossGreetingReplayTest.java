package com.getjobs.worker.boss;

import org.json.JSONObject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Optional local replay against db/getjobs.db; skipped when the local database is absent. */
@EnabledIfEnvironmentVariable(named = "BOSS_GREETING_REPLAY", matches = "1")
class BossGreetingReplayTest {
    @Test
    void replayStoredGreetingsAgainstCurrentValidator() throws Exception {
        Path db = Path.of(System.getProperty("boss.replay.db", "db/getjobs.db"));
        Assumptions.assumeTrue(Files.isRegularFile(db));

        try (Connection connection = DriverManager.getConnection(
                "jdbc:sqlite:" + db.toAbsolutePath().toString().replace('\\', '/'));
             Statement statement = connection.createStatement()) {
            String resume;
            try (ResultSet rows = statement.executeQuery(
                    "SELECT introduce FROM ai WHERE TRIM(COALESCE(introduce,''))<>'' ORDER BY id LIMIT 1")) {
                Assumptions.assumeTrue(rows.next());
                resume = rows.getString(1);
            }

            int total = 0;
            int strict = 0;
            int lenient = 0;
            int rejected = 0;
            StringBuilder details = new StringBuilder();
            try (ResultSet rows = statement.executeQuery(
                    "SELECT company_name, job_name, greeting_text, job_description FROM boss_data "
                            + "WHERE TRIM(COALESCE(greeting_text,''))<>'' ORDER BY id DESC")) {
                while (rows.next()) {
                    total++;
                    String company = rows.getString(1);
                    String job = rows.getString(2);
                    String greeting = rows.getString(3);
                    String jd = rows.getString(4);
                    String evidenceQuote = longestCommonSubstring(
                            normalize(greeting), normalize(resume));
                    String requirementQuote = longestCommonSubstring(
                            normalize(greeting), normalize(jd));
                    String raw = new JSONObject()
                            .put("greeting", greeting)
                            .put("used_evidence_quote", evidenceQuote)
                            .put("used_requirement_quote", requirementQuote)
                            .toString();

                    Boss.GreetingValidationResult strictResult =
                            Boss.parseGroundedGreeting(raw, jd, resume, false);
                    Boss.GreetingValidationResult lenientResult =
                            Boss.parseGroundedGreeting(raw, jd, resume, true);
                    String outcome;
                    if (strictResult.accepted()) {
                        strict++;
                        outcome = "STRICT";
                    } else if (lenientResult.accepted()) {
                        lenient++;
                        outcome = "LENIENT";
                    } else {
                        rejected++;
                        outcome = "REJECTED";
                    }
                    String detailReason = strictResult.accepted()
                            ? strictResult.reason() : lenientResult.reason();
                    details.append(outcome).append('\t')
                            .append(safe(company)).append('\t')
                            .append(safe(job)).append('\t')
                            .append(detailReason).append('\n');
                }
            }

            String summary = "greeting-replay best-effort total=" + total + " strict=" + strict
                    + " lenient=" + lenient + " rejected=" + rejected;
            System.out.println(summary);
            Path report = Path.of("build/reports/greeting-replay.txt");
            Files.createDirectories(report.getParent());
            Files.writeString(report, summary + "\n" + details);
            assertTrue(total > 0, "expected historical greetings in " + db);
        }
    }

    private static String longestCommonSubstring(String left, String right) {
        if (left.isEmpty() || right.isEmpty()) return "";
        int[] previous = new int[right.length() + 1];
        int bestLength = 0;
        int bestStart = 0;
        for (int i = 1; i <= left.length(); i++) {
            int[] current = new int[right.length() + 1];
            for (int j = 1; j <= right.length(); j++) {
                if (left.charAt(i - 1) != right.charAt(j - 1)) continue;
                current[j] = previous[j - 1] + 1;
                if (current[j] > bestLength) {
                    bestLength = current[j];
                    bestStart = i - bestLength;
                }
            }
            previous = current;
        }
        return left.substring(bestStart, bestStart + bestLength);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{IsHan}a-z0-9+#]", "");
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace('\t', ' ').replace('\n', ' ');
    }
}
