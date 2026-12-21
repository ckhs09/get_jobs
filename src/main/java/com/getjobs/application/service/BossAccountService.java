package com.getjobs.application.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Boss 登录账号及其 Cookie。一个浏览器上下文同一时刻只加载一个账号，
 * 但多个账号的登录态分别保存，切换时不会覆盖另一账号。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BossAccountService {
    private final JdbcTemplate jdbcTemplate;
    private final CookieService cookieService;

    @PostConstruct
    public void ensureTableAndMigrate() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS boss_account (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_name VARCHAR(100) NOT NULL,
                    cookie_value TEXT NOT NULL DEFAULT '',
                    active INTEGER NOT NULL DEFAULT 0,
                    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
                )""");
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM boss_account", Integer.class);
        if (count != null && count == 0) {
            String legacyCookie = "";
            var legacy = cookieService.getCookieByPlatform("boss");
            if (legacy != null && legacy.getCookieValue() != null) {
                legacyCookie = legacy.getCookieValue();
            }
            jdbcTemplate.update(
                    "INSERT INTO boss_account(account_name,cookie_value,active,created_at,updated_at) VALUES (?,?,?,?,?)",
                    "账号1", legacyCookie, 1, LocalDateTime.now(), LocalDateTime.now());
            log.info("已将旧 Boss 登录态迁移到账号1");
        } else if (count != null && count > 0) {
            Integer active = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM boss_account WHERE active=1", Integer.class);
            if (active == null || active == 0) {
                jdbcTemplate.update("UPDATE boss_account SET active=1 WHERE id=(SELECT MIN(id) FROM boss_account)");
            }
        }
    }

    public synchronized long getActiveAccountId() {
        Long id = jdbcTemplate.queryForObject("SELECT id FROM boss_account WHERE active=1 ORDER BY id LIMIT 1", Long.class);
        if (id == null) {
            id = jdbcTemplate.queryForObject("SELECT id FROM boss_account ORDER BY id LIMIT 1", Long.class);
        }
        if (id == null) {
            throw new IllegalStateException("Boss账号不存在");
        }
        return id;
    }

    public Map<String, Object> getAccount(long id) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id,account_name,cookie_value,active,created_at,updated_at FROM boss_account WHERE id=?", id);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Boss账号不存在: " + id);
        }
        return rows.get(0);
    }

    public List<Map<String, Object>> listAccounts(long activeId) {
        return jdbcTemplate.query("""
                SELECT id, account_name,
                       CASE WHEN cookie_value IS NOT NULL AND length(trim(cookie_value)) > 0 THEN 1 ELSE 0 END AS has_cookie,
                       created_at, updated_at
                FROM boss_account ORDER BY id
                """, (rs, rowNum) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            long id = rs.getLong("id");
            item.put("id", id);
            item.put("name", rs.getString("account_name"));
            item.put("active", id == activeId);
            item.put("loggedIn", rs.getInt("has_cookie") == 1);
            item.put("createdAt", rs.getString("created_at"));
            item.put("updatedAt", rs.getString("updated_at"));
            return item;
        });
    }

    public synchronized long createAccount(String name) {
        String accountName = name == null ? "" : name.trim();
        if (accountName.isEmpty()) {
            throw new IllegalArgumentException("账号名称不能为空");
        }
        if (accountName.length() > 100) {
            throw new IllegalArgumentException("账号名称不能超过100个字符");
        }
        jdbcTemplate.update(
                "INSERT INTO boss_account(account_name,cookie_value,active,created_at,updated_at) VALUES (?,?,?,?,?)",
                accountName, "", 0, LocalDateTime.now(), LocalDateTime.now());
        Long id = jdbcTemplate.queryForObject("SELECT last_insert_rowid()", Long.class);
        if (id == null) throw new IllegalStateException("创建Boss账号失败");
        return id;
    }

    public synchronized void selectAccount(long id) {
        getAccount(id);
        jdbcTemplate.update("UPDATE boss_account SET active=0,updated_at=?", LocalDateTime.now());
        jdbcTemplate.update("UPDATE boss_account SET active=1,updated_at=? WHERE id=?", LocalDateTime.now(), id);
    }

    public String getCookieValue(long id) {
        return (String) getAccount(id).get("cookie_value");
    }

    public List<Long> accountIds() {
        return jdbcTemplate.query("SELECT id FROM boss_account ORDER BY id",
                (rs, rowNum) -> rs.getLong("id"));
    }

    public boolean hasCookie(long id) {
        String value = getCookieValue(id);
        return value != null && !value.isBlank();
    }

    public void saveCookie(long id, String cookieJson, String remark) {
        getAccount(id);
        jdbcTemplate.update("UPDATE boss_account SET cookie_value=?,updated_at=? WHERE id=?",
                cookieJson == null ? "" : cookieJson, LocalDateTime.now(), id);
        log.info("保存 Boss 账号 {} Cookie 成功，remark={}", id, remark);
    }

    public void clearCookie(long id, String remark) {
        getAccount(id);
        jdbcTemplate.update("UPDATE boss_account SET cookie_value='',updated_at=? WHERE id=?", LocalDateTime.now(), id);
        log.info("已清空 Boss 账号 {} Cookie，remark={}", id, remark);
    }

    public String getAccountName(long id) {
        return String.valueOf(getAccount(id).get("account_name"));
    }
}
