package com.getjobs.worker.boss;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BossJobFilterTest {

    @Test
    void rejectsJobThatExplicitlyExcludesUnfinishedStudents() {
        String jd = "看清楚再投！只安排线下面试，！未毕业请勿投递！\n\n【岗位职责】\n1. 对接业务需求。";
        assertEquals("未毕业请勿投递", Boss.findDescriptionExclusion(jd));
    }

    @Test
    void rejectsJobThatExplicitlyRejectsMassApplications() {
        String jd = "请仔细阅读岗位要求，不要海投，谢谢！";
        assertEquals("不要海投", Boss.findDescriptionExclusion(jd));
    }

    @Test
    void allowsNormalJobDescription() {
        assertNull(Boss.findDescriptionExclusion("岗位职责：负责 AI 应用开发与落地。"));
    }

    @Test
    void rejectsExplicitlyWrongGraduationCohort() {
        assertEquals("岗位限定2028届",
                Boss.findCohortExclusion("2028届AI应用实习生", "负责 Agent 应用开发"));
        assertEquals("岗位限定2028届",
                Boss.findCohortExclusion("AI应用实习生", "本岗位仅限2028届在校生"));
        assertNull(Boss.findCohortExclusion("AI应用工程师", "面向2027届及2028届毕业生"));
    }
}
