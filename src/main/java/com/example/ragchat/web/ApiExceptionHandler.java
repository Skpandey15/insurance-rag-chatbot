package com.example.ragchat.web;

import com.example.ragchat.chat.ConversationAccessException;
import com.example.ragchat.chat.SessionLimitException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    /** The database is unreachable or timed out: say "try again" (503), not "we are broken" (500). */
    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    public ResponseEntity<Map<String, String>> databaseUnavailable(RuntimeException e) {
        log.warn("Database unavailable: {}", e.toString());
        return unavailable("The service is temporarily unavailable. Please try again in a few seconds.", 5);
    }

    /** Signed in, but this conversation belongs to someone else. */
    @ExceptionHandler(ConversationAccessException.class)
    public ResponseEntity<Map<String, String>> notYours(ConversationAccessException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
    }

    /** Too many live conversations: refuse new ones rather than run out of memory. */
    @ExceptionHandler(SessionLimitException.class)
    public ResponseEntity<Map<String, String>> tooManySessions(SessionLimitException e) {
        log.warn("{}", e.getMessage());
        return unavailable("The service is busy right now. Please try again in a minute.", 30);
    }

    private static ResponseEntity<Map<String, String>> unavailable(String message, int retryAfterSeconds) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, Integer.toString(retryAfterSeconds))
                .body(Map.of("error", message));
    }
}
