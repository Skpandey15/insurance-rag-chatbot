package com.example.ragchat.web;

import com.example.ragchat.chat.ConversationAccessException;
import com.example.ragchat.chat.RequestCancelledException;
import com.example.ragchat.chat.SessionLimitException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.UncategorizedSQLException;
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

    /**
     * Postgres SQLSTATE 55P03, "canceling statement due to lock timeout". Spring 7's default translator (SQLExceptionSubclassTranslator)
     * does not map it, so it arrives as an UncategorizedSQLException; found by the live check in eval/db-timeouts-2026-12-21/ (a
     * unit test that used the older error-code translator had said it was mapped).
     */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    /** True for the one uncategorised SQL error that means "someone else holds a lock; try again". */
    public static boolean isLockTimeout(Throwable t) {
        return t instanceof UncategorizedSQLException u
                && u.getSQLException() != null
                && LOCK_NOT_AVAILABLE.equals(u.getSQLException().getSQLState());
    }

    /** A lock wait that hit {@code lock_timeout} is "try again" (503); any other uncategorised SQL error is our bug (500). */
    @ExceptionHandler(UncategorizedSQLException.class)
    public ResponseEntity<Map<String, String>> uncategorizedSql(UncategorizedSQLException e) {
        if (isLockTimeout(e)) {
            return databaseUnavailable(e);
        }
        log.error("Unexpected database error", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", "Something went wrong. Please try again."));
    }

    /**
     * The request ran past {@code app.timeouts.request-deadline-seconds} and was stopped. "Try again" (503), not an error
     * of ours: the usual cause is a slow database or a slow Claude call, which may well have recovered in a few seconds.
     */
    @ExceptionHandler({RequestDeadlineException.class, RequestCancelledException.class})
    public ResponseEntity<Map<String, String>> tooSlow(RuntimeException e) {
        log.warn("Request stopped: {}", e.getMessage());
        return unavailable("That is taking too long right now. Please try again in a few seconds.", 5);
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
