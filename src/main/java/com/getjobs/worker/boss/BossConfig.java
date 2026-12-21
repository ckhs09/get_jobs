package com.getjobs.worker.boss;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * @author loks666
 * 项目链接: <a href="https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 *
 * Boss配置数据类
 * 配置加载由 BossConfigLoaderService 负责
 */
@Data
public class BossConfig {
    /**
     * 用于打招呼的语句
     */
    private String sayHi;

    /**
     * 开发者模式
     */
    private Boolean debugger;

    /**
     * 搜索关键词列表
     */
    private List<String> keywords;

    /**
     * 城市编码
     */
    private List<String> cityCode;

    /**
     * 自定义城市编码映射
     */
    private Map<String, String> customCityCode;

    /**
     * 行业列表
     */
    private List<String> industry;

    /**
     * 工作经验要求
     */
    private List<String> experience;

    /**
     * 工作类型
     */
    private String jobType;

    /**
     * 薪资范围（多选）
     */
    private java.util.List<String> salary;

    /**
     * 学历要求列表
     */
    private List<String> degree;

    /**
     * 公司规模列表
     */
    private List<String> scale;

    /**
     * 公司融资阶段列表
     */
    private List<String> stage;

    /**
     * 是否开放AI检测
     */
    private Boolean enableAI;

    /**
     * 是否启用 HR 活跃过滤（兼容旧开关；白名单非空时也会生效）
     */
    private Boolean filterDeadHR;

    /**
     * 是否发送图片简历
     */
    private Boolean sendImgResume;

    /**
     * 目标薪资
     */
    private List<Integer> expectedSalary;

    /**
     * 等待时间
     */
    private String waitTime;

    /**
     * HR 活跃白名单关键词（如：今日活跃、3日内活跃）。
     * 非空时：活跃描述需包含其中任一关键词才投递；空则不做活跃白名单限制。
     */
    private List<String> deadStatus;

    /** 每日成功打招呼上限；空则用程序默认 */
    private Integer dailyGreetLimit;
    /** 每小时成功打招呼上限 */
    private Integer hourlyGreetLimit;
    /** 单个关键词最多点开详情次数 */
    private Integer maxDetailClicks;
    /** 每成功打招呼多少个后长休息 */
    private Integer batchGreetSize;
    /** 批次休息最短秒数 */
    private Integer batchRestMinSeconds;
    /** 批次休息最长秒数 */
    private Integer batchRestMaxSeconds;
}
