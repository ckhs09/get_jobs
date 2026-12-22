package com.getjobs;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

@SpringBootApplication(scanBasePackages = "com.getjobs")
@EnableScheduling
@EnableAsync
public class GetJobsApplication {
    private static final List<String> INITIAL_SCHEMA = List.of(
            "CREATE TABLE IF NOT EXISTS config (id INTEGER PRIMARY KEY AUTOINCREMENT, config_key TEXT, config_value TEXT, config_type TEXT, category TEXT, description TEXT, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS ai (id INTEGER PRIMARY KEY AUTOINCREMENT, introduce TEXT, prompt TEXT, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS boss_config (id INTEGER PRIMARY KEY AUTOINCREMENT, debugger INTEGER, wait_time INTEGER, keywords TEXT, city_code TEXT, industry TEXT, job_type TEXT, experience TEXT, degree TEXT, salary TEXT, scale TEXT, stage TEXT, say_hi TEXT, expected_salary_min INTEGER, expected_salary_max INTEGER, enable_ai INTEGER, send_img_resume INTEGER, filter_dead_hr INTEGER, dead_status TEXT, daily_greet_limit INTEGER DEFAULT 40, hourly_greet_limit INTEGER DEFAULT 6, max_detail_clicks INTEGER DEFAULT 50, batch_greet_size INTEGER DEFAULT 8, batch_rest_min_seconds INTEGER DEFAULT 90, batch_rest_max_seconds INTEGER DEFAULT 240, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS boss_option (id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, name TEXT, code TEXT, sort_order INTEGER, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS boss_industry (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, code INTEGER, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS boss_blacklist (id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, value TEXT, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS boss_data (id INTEGER PRIMARY KEY AUTOINCREMENT, encrypt_id TEXT, encrypt_user_id TEXT, company_name TEXT, job_name TEXT, salary TEXT, location TEXT, experience TEXT, degree TEXT, hr_name TEXT, hr_position TEXT, hr_active_status TEXT, delivery_status TEXT, job_description TEXT, greeting_text TEXT DEFAULT '', greeting_source TEXT DEFAULT '', ai_audit TEXT DEFAULT '', job_url TEXT, recruitment_status TEXT, company_address TEXT, industry TEXT, introduce TEXT, financing_stage TEXT, company_scale TEXT, created_at TEXT, updated_at TEXT)",
            "CREATE TABLE IF NOT EXISTS job51_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT, job_area TEXT, salary TEXT, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS job51_option (id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, name TEXT, code TEXT, sort_order INTEGER, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS job51_data (job_id BIGINT PRIMARY KEY, job_title TEXT, job_link TEXT, job_salary_text TEXT, job_area TEXT, job_edu_req TEXT, job_exp_req TEXT, job_publish_time TEXT, comp_id BIGINT, comp_name TEXT, comp_industry TEXT, comp_scale TEXT, hr_id TEXT, hr_name TEXT, hr_title TEXT, delivered INTEGER DEFAULT 0, create_time TEXT, update_time TEXT)",
            "CREATE TABLE IF NOT EXISTS liepin_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT, city TEXT, salary_code TEXT, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS liepin_option (id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, name TEXT, code TEXT, sort_order INTEGER, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS liepin_data (job_id BIGINT PRIMARY KEY, job_title TEXT, job_link TEXT, job_salary_text TEXT, job_area TEXT, job_edu_req TEXT, job_exp_req TEXT, job_publish_time TEXT, comp_id BIGINT, comp_name TEXT, comp_industry TEXT, comp_scale TEXT, hr_id TEXT, hr_name TEXT, hr_title TEXT, hr_im_id TEXT, delivered INTEGER DEFAULT 0, create_time DATETIME, update_time DATETIME)",
            "CREATE TABLE IF NOT EXISTS zhilian_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT, city_code TEXT, salary TEXT, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS zhilian_option (id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, name TEXT, code TEXT, sort_order INTEGER, created_at DATETIME, updated_at DATETIME)",
            "CREATE TABLE IF NOT EXISTS zhilian_data (id INTEGER PRIMARY KEY AUTOINCREMENT, job_id TEXT, job_title TEXT, job_link TEXT, salary TEXT, location TEXT, experience TEXT, degree TEXT, company_name TEXT, delivery_status TEXT DEFAULT '未投递', create_time DATETIME, update_time DATETIME)"
    );

    public static void main(String[] args) throws Exception {
        Path databaseDir = Path.of("db");
        Files.createDirectories(databaseDir);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:./db/getjobs.db");
             Statement statement = connection.createStatement()) {
            for (String ddl : INITIAL_SCHEMA) {
                statement.execute(ddl);
            }
        }
        SpringApplication.run(GetJobsApplication.class, args);
    }
}
