package com.example.ragchat.guard;

import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Regex-based PII redaction applied BEFORE text reaches the LLM, the logs or the database
 * (design doc, section 7). Regexes catch the obvious formats; a production system would add an NER model.
 */
@Component
public class PiiRedactor {

    private static final Pattern SSN = Pattern.compile("\\b\\d{3}-\\d{2}-\\d{4}\\b");
    private static final Pattern CARD = Pattern.compile("(?<!\\d)(?:\\d[ -]?){13,16}(?!\\d)");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    // "policy 12345678", "policy number is AB-123456", "claim #998877" - must contain a digit to avoid
    // redacting ordinary words ("policy coverage").
    private static final Pattern POLICY_OR_CLAIM_ID = Pattern.compile(
            "(?i)\\b(policy|claim)\\s*(?:number|no\\.?|#)?\\s*(?:is|:|#)?\\s*((?=[A-Z0-9-]*\\d)[A-Z0-9-]{6,})");
    private static final Pattern PHONE =
            Pattern.compile("(?<!\\d)(?:\\+?1[\\s.-]?)?\\(?\\d{3}\\)?[\\s.-]?\\d{3}[\\s.-]?\\d{4}(?!\\d)");

    public String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String t = SSN.matcher(text).replaceAll("[SSN]");
        t = CARD.matcher(t).replaceAll("[CARD]");
        t = EMAIL.matcher(t).replaceAll("[EMAIL]");
        t = POLICY_OR_CLAIM_ID.matcher(t).replaceAll("$1 [ID]");
        t = PHONE.matcher(t).replaceAll("[PHONE]");
        return t;
    }
}
