package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.guard.IntentGuard;
import com.example.ragchat.guard.PiiRedactor;
import com.example.ragchat.llm.LlmClient;
import com.example.ragchat.ops.ServiceMode;
import com.example.ragchat.retrieval.Retriever;
import com.example.ragchat.store.ConversationRepository;
import org.junit.jupiter.api.Test;

/** Hand-off only is the switch for "the answers may be wrong": nothing is looked up or generated, for any question. */
class ChatServiceKillSwitchTest {

    @Test
    void everyQuestionIsHandedToARepresentativeAndNothingIsLookedUp() {
        SessionStore store = mock(SessionStore.class);
        when(store.getOrCreate(anyString())).thenReturn(new Session());
        Retriever retriever = mock(Retriever.class);
        LlmClient llm = mock(LlmClient.class);
        AppProperties props = new AppProperties(null, null, null, null, false, null, null, null,
                new AppProperties.Chat(6, 30, 1000), null, null);
        ChatService service = new ChatService(props, new PiiRedactor(), new IntentGuard(), retriever, mock(AnswerGate.class),
                llm, store, mock(ConversationRepository.class), ChatMetrics.noop(), () -> ServiceMode.HANDOFF_ONLY);
        StringBuilder shown = new StringBuilder();

        ChatResult result = service.chat(new ChatRequest(null, "Does collision cover hail?", null), shown::append);

        assertThat(result.decision()).isEqualTo("HANDOFF");
        assertThat(result.answer()).startsWith("I can't answer questions right now.").isEqualTo(shown.toString());
        assertThat(result.handoff()).isTrue();
        assertThat(result.citations()).isEmpty();
        verifyNoInteractions(retriever, llm);
    }
}
