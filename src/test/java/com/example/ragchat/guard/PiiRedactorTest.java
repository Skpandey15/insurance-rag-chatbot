package com.example.ragchat.guard;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PiiRedactorTest {

    private final PiiRedactor redactor = new PiiRedactor();

    @Test
    void redactsCommonIdentifiers() {
        String out = redactor.redact("SSN 123-45-6789, email jane.doe@example.com, call (555) 123-4567, card 4111 1111 1111 1111");
        assertThat(out).contains("[SSN]", "[EMAIL]", "[PHONE]", "[CARD]");
        assertThat(out).doesNotContain("123-45-6789", "jane.doe@example.com", "4111");
    }

    @Test
    void redactsPolicyAndClaimNumbers() {
        assertThat(redactor.redact("my policy number is AB-123456")).doesNotContain("123456");
        assertThat(redactor.redact("claim #99887766 status")).doesNotContain("99887766");
    }

    @Test
    void leavesOrdinaryInsuranceTextAlone() {
        String text = "Does my policy coverage include hail damage up to $1,000?";
        assertThat(redactor.redact(text)).isEqualTo(text);
    }
}
