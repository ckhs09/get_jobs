package com.getjobs.worker.boss;

import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BossService;
import com.getjobs.worker.manager.PlaywrightManager;
import com.microsoft.playwright.Locator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BossSalaryTest {
    private final Boss boss = new Boss(mock(BossService.class), mock(AiService.class),
            mock(PlaywrightManager.class));

    @ParameterizedTest
    @CsvSource({
            "5-7K, true", "4-8K, true", "25-35K, true", "8-15K, false", "18-25K, false",
            "1.5-2万, false", "10K-15K, false", "8—20Ｋ·13薪, false",
            "8-20K·16薪, false", "8000-15000, false", "暂未公布, false",
            "面议, false", "2027届薪资面议, false"
    })
    void listOnlyRejectsKnownSalaryOutsideExpectedRange(String salary, boolean rejected) {
        assertEquals(rejected, ReflectionTestUtils.invokeMethod(boss, "isListSalaryOutsideExpected", salary));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "暂未公布", "面议", "2027届薪资面议"})
    void unknownListSalaryRequiresDetailsButDoesNotPassFinalSalaryCheck(String salary) {
        assertEquals(false, ReflectionTestUtils.invokeMethod(boss, "isListSalaryOutsideExpected", (Object) salary));
        assertEquals(true, ReflectionTestUtils.invokeMethod(boss, "isSalaryNotExpected", (Object) salary));
    }

    @ParameterizedTest
    @CsvSource({
            "AI应用工程师 2027届 300个岗位 10-18K·13薪, 10-18K·13薪",
            "实习工程师 150-220元/天 3个月, 150-220元/天",
            "AI工程师 １.５—２万, 1.5—2万"
    })
    void fullCardExtractionKeepsSalaryUnitsInsteadOfGraduationYear(String text, String salary) {
        assertEquals(salary, BossSalaryText.extract(text));
    }

    @Test
    void cardNumbersWithoutSalaryUnitsAreNotMistakenForPay() {
        assertEquals("", BossSalaryText.extract("AI应用工程师 2027届 300个岗位 3-5年经验"));
    }

    @Test
    void legacySalaryFontDigitsAreDecodedBeforeFiltering() {
        String encoded = "\uE8F1\uE8F0-\uE8F1\uE8F5K";
        assertEquals("10-15K", boss.decodeSalary(encoded));
        assertEquals(false, ReflectionTestUtils.invokeMethod(boss, "isSalaryNotExpected", encoded));
    }

    @Test
    void listApiSalaryIsUsedEvenWhenCardHasNoSalaryNode() {
        ReflectionTestUtils.invokeMethod(boss, "ingestJobListJson", """
                {"zpData":{"jobList":[
                  {"encryptJobId":"job-a","salaryDesc":"12-18K"},
                  {"encryptId":"job-b","salaryText":"9-12K"}
                ]}}
                """);
        Locator card = mock(Locator.class);
        assertEquals("12-18K", ReflectionTestUtils.invokeMethod(boss, "resolveListSalary", card, "job-a"));
        assertEquals("9-12K", ReflectionTestUtils.invokeMethod(boss, "resolveListSalary", card, "job-b"));
        verifyNoInteractions(card);
    }
}
