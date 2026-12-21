package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A request cancelled by the deadline (its thread interrupted) must stop between steps instead of finishing and saving. */
class ChatServiceCancellationTest {

    @AfterEach
    void clearTheInterruptFlag() {
        Thread.interrupted();
    }

    @Test
    void aRequestThatWasNotCancelledCarriesOn() {
        assertThatCode(ChatService::checkNotCancelled).doesNotThrowAnyException();
    }

    @Test
    void aRequestWhoseThreadWasInterruptedStops() {
        Thread.currentThread().interrupt();
        assertThatThrownBy(ChatService::checkNotCancelled).isInstanceOf(RequestCancelledException.class);
    }

    @Test
    void checkingDoesNotClearTheInterruptSoEveryLaterStepStopsToo() {
        Thread.currentThread().interrupt();
        assertThatThrownBy(ChatService::checkNotCancelled).isInstanceOf(RequestCancelledException.class);
        assertThatThrownBy(ChatService::checkNotCancelled).isInstanceOf(RequestCancelledException.class);
    }
}
