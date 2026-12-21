package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.store.ConversationRepository.OwnerRef;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** The rules that keep one signed-in caller out of another caller's conversation. */
class OwnerBindingTest {

    private static final Function<String, Optional<OwnerRef>> NO_LOG = id -> Optional.empty();

    private static Session used(String owner) {
        Session s = Session.restore(java.util.List.of(), "CA", "auto", null, owner);
        s.addExchange("q", "a");
        return s;
    }

    @Test
    void aNewConversationIsClaimedByItsCaller() {
        Session fresh = new Session();
        ChatService.bindOwner(fresh, "c1", "alice", false, NO_LOG);
        assertThat(fresh.owner()).isEqualTo("alice");
    }

    @Test
    void theOwnerMayContinueAndSomeoneElseMayNot() {
        Session s = used("alice");
        ChatService.bindOwner(s, "c1", "alice", true, NO_LOG);
        assertThatThrownBy(() -> ChatService.bindOwner(s, "c1", "mallory", true, NO_LOG)).isInstanceOf(ConversationAccessException.class);
        assertThat(s.owner()).isEqualTo("alice");
    }

    @Test
    void aConversationOpenedWhileAuthenticationWasOffCannotBeClaimedLater() {
        Session anonymous = used(null);
        assertThatThrownBy(() -> ChatService.bindOwner(anonymous, "c1", "alice", true, NO_LOG)).isInstanceOf(ConversationAccessException.class);
        assertThat(anonymous.owner()).isNull();
    }

    @Test
    void anExpiredSessionWhoseLogRowBelongsToSomeoneElseCannotBeTakenOverByQuotingItsId() {
        Function<String, Optional<OwnerRef>> log = id -> Optional.of(new OwnerRef("alice"));
        Session fresh = new Session();
        assertThatThrownBy(() -> ChatService.bindOwner(fresh, "c1", "mallory", true, log)).isInstanceOf(ConversationAccessException.class);
        assertThat(fresh.owner()).isNull();
        Session sameUser = new Session();
        ChatService.bindOwner(sameUser, "c1", "alice", true, log);       // the real owner resuming after the session expired
        assertThat(sameUser.owner()).isEqualTo("alice");
    }

    @Test
    void aLogRowWithNoOwnerIsNotAvailableToASignedInCaller() {
        Function<String, Optional<OwnerRef>> log = id -> Optional.of(new OwnerRef(null));
        assertThatThrownBy(() -> ChatService.bindOwner(new Session(), "c1", "alice", true, log)).isInstanceOf(ConversationAccessException.class);
    }

    @Test
    void theLogIsOnlyQueriedWhenTheClientSuppliedTheId() {
        AtomicInteger lookups = new AtomicInteger();
        Function<String, Optional<OwnerRef>> counting = id -> {
            lookups.incrementAndGet();
            return Optional.empty();
        };
        ChatService.bindOwner(new Session(), "c1", "alice", false, counting);   // an id we just issued cannot be in the log
        assertThat(lookups).hasValue(0);
        ChatService.bindOwner(new Session(), "c2", "alice", true, counting);
        assertThat(lookups).hasValue(1);
    }
}
