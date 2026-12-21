package com.getjobs.application.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 按 Boss 账号记录成功打招呼时间，支持滚动小时额度和每日额度。 */
@Service
@RequiredArgsConstructor
public class BossQuotaService {
    private final JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void ensureTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS boss_account_usage (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_id INTEGER NOT NULL,
                    occurred_at_ms INTEGER NOT NULL
                )""");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_boss_account_usage_time ON boss_account_usage(account_id, occurred_at_ms)");
    }

    public void recordSuccess(long accountId) {
        jdbcTemplate.update("INSERT INTO boss_account_usage(account_id,occurred_at_ms) VALUES (?,?)",
                accountId, System.currentTimeMillis());
    }

    public int countToday(long accountId) {
        long start = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return countSince(accountId, start);
    }

    public int countLastHour(long accountId) {
        return countSince(accountId, System.currentTimeMillis() - Duration.ofHours(1).toMillis());
    }

    public Long nextHourlyAvailableAt(long accountId, int hourlyLimit) {
        if (hourlyLimit <= 0) return System.currentTimeMillis();
        long cutoff = System.currentTimeMillis() - Duration.ofHours(1).toMillis();
        Integer count = countSince(accountId, cutoff);
        if (count < hourlyLimit) return System.currentTimeMillis();
        Long oldest = jdbcTemplate.queryForObject(
                "SELECT occurred_at_ms FROM boss_account_usage WHERE account_id=? AND occurred_at_ms>=? ORDER BY occurred_at_ms LIMIT 1",
                Long.class, accountId, cutoff);
        return oldest == null ? System.currentTimeMillis() : oldest + Duration.ofHours(1).toMillis();
    }

    public Long nextDailyAvailableAt(long accountId, int dailyLimit) {
        if (dailyLimit <= 0 || countToday(accountId) < dailyLimit) return System.currentTimeMillis();
        long tomorrow = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return tomorrow;
    }

    public Map<String, Object> snapshot(long accountId, int hourlyLimit, int dailyLimit) {
        int hourlyUsed = countLastHour(accountId);
        int dailyUsed = countToday(accountId);
        Long hourAt = nextHourlyAvailableAt(accountId, hourlyLimit);
        Long dayAt = nextDailyAvailableAt(accountId, dailyLimit);
        long next = Math.max(hourAt == null ? 0 : hourAt, dayAt == null ? 0 : dayAt);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("hourlyUsed", hourlyUsed);
        result.put("hourlyLimit", hourlyLimit);
        result.put("hourlyRemaining", Math.max(0, hourlyLimit - hourlyUsed));
        result.put("dailyUsed", dailyUsed);
        result.put("dailyLimit", dailyLimit);
        result.put("dailyRemaining", Math.max(0, dailyLimit - dailyUsed));
        result.put("nextAvailableAt", next <= System.currentTimeMillis() ? null : next);
        return result;
    }

    public List<Long> accountIds() {
        return jdbcTemplate.query("SELECT id FROM boss_account ORDER BY id",
                (rs, rowNum) -> rs.getLong("id"));
    }

    private int countSince(long accountId, long sinceMs) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM boss_account_usage WHERE account_id=? AND occurred_at_ms>=?",
                Integer.class, accountId, sinceMs);
        return count == null ? 0 : count;
    }
}
