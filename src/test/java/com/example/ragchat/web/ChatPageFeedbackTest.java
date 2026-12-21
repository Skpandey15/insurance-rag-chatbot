package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/**
 * A static check of the chat page (there is no JavaScript test runner in this build): the feedback code in {@code renderFinal} must
 * not offer feedback on an answer that was not stored, and must not say "Thanks" unless the server accepted the feedback.
 * The behaviour was also run against a stub DOM in node: eval/load-test-2026-12-22/page_feedback_check.js.
 *
 * <p>Why: a turn whose conversation/log write failed is answered with {@code "stored": false} (ChatService). It has no message
 * row, so /v1/feedback refuses it, and the page used to thank the customer anyway because it never looked at the response.
 */
class ChatPageFeedbackTest {

    private static String renderFinal;

    @BeforeAll
    static void readThePage() throws IOException {
        String page;
        try (InputStream in = new ClassPathResource("static/index.html").getInputStream()) {
            page = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        int start = page.indexOf("function renderFinal(");
        int end = page.indexOf("function handleEvent(");
        assertThat(start).as("renderFinal is in the page").isGreaterThanOrEqualTo(0);
        assertThat(end).as("handleEvent follows renderFinal").isGreaterThan(start);
        renderFinal = page.substring(start, end);
    }

    @Test
    void feedbackButtonsAreOnlyBuiltForAnAnswerThatWasStored() {
        int guard = renderFinal.indexOf("if (r.stored !== false) {");
        int buttons = renderFinal.indexOf("document.createElement('button')");
        int append = renderFinal.indexOf("meta.appendChild(fb)");

        assertThat(guard).as("the feedback block is guarded by r.stored !== false").isGreaterThanOrEqualTo(0);
        assertThat(buttons).as("the buttons are created after (inside) the guard").isGreaterThan(guard);
        assertThat(append).as("the feedback block is attached after (inside) the guard").isGreaterThan(buttons);
        assertThat(renderFinal.indexOf("meta.appendChild(fb)", append + 1)).as("the feedback block is attached once").isEqualTo(-1);
    }

    @Test
    void theCustomerIsThankedOnlyAfterTheServerSaidOk() {
        int fetch = renderFinal.indexOf("fetch('/v1/feedback'");
        int okCheck = renderFinal.indexOf("if (!resp.ok)");
        int thanks = renderFinal.indexOf("Thanks for the feedback");

        assertThat(fetch).as("the response of the feedback call is kept").isGreaterThanOrEqualTo(0);
        assertThat(renderFinal).contains("const resp = await fetch('/v1/feedback'");
        assertThat(okCheck).as("the response is checked").isGreaterThan(fetch);
        assertThat(thanks).as("the thanks comes after the check").isGreaterThan(okCheck);
    }

    @Test
    void aFailedFeedbackCallIsReportedToTheCustomer() {
        assertThat(renderFinal).contains("catch (e)").contains("Could not save your feedback");
        assertThat(renderFinal.indexOf("Could not save your feedback"))
                .as("the failure text is in the catch block, after the thanks")
                .isGreaterThan(renderFinal.indexOf("Thanks for the feedback"));
    }

    @Test
    void theNotSavedBadgeIsStillShownForAnUnstoredAnswer() {
        assertThat(renderFinal).contains("if (r.stored === false) meta.append(badge('this answer could not be saved");
    }
}
