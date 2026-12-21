package com.getjobs.worker.boss;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Salary text normalization and extraction; unrelated card numbers are ignored. */
final class BossSalaryText {
    private static final Pattern SALARY = Pattern.compile(
            "(?i)(?<![\\d.])\\d+(?:\\.\\d+)?\\s*(?:[k万萬]\\s*)?"
            + "(?:[-~～—–－到至]\\s*\\d+(?:\\.\\d+)?\\s*)?"
            + "(?:[k万萬]|元\\s*(?:[/／]\\s*(?:天|日|月))?)"
            + "(?:\\s*[·•]\\s*\\d+薪)?");

    private BossSalaryText() {}

    static String normalize(String text) {
        if (text == null) return "";
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        StringBuilder result = new StringBuilder(normalized.length());
        for (char character : normalized.toCharArray()) {
            result.append(character >= '\uE8F0' && character <= '\uE8F9'
                    ? (char) ('0' + character - '\uE8F0') : character);
        }
        return result.toString().trim();
    }

    static String extract(String cardText) {
        Matcher matcher = SALARY.matcher(normalize(cardText));
        return matcher.find() ? matcher.group().trim() : "";
    }
}
