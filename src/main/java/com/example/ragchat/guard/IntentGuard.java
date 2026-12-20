package com.example.ragchat.guard;

import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Cheap, deterministic input guard that runs BEFORE any retrieval or LLM call.
 *
 * <p>Rules are intentionally simple and auditable. A production version would add a small classifier model for
 * the long tail, but rules still make sense as the first, free, predictable layer.
 */
@Component
public class IntentGuard {

    private static final Pattern INJECTION = Pattern.compile(
            "(?i)(ignore\\s+(all\\s+|any\\s+|the\\s+)?(previous|prior|above|earlier)\\s+(instructions|prompts|rules)"
                    + "|disregard\\s+(all\\s+|the\\s+)?(previous|prior|system)"
                    + "|reveal\\s+(your\\s+|the\\s+)?(system\\s+)?(prompt|instructions)"
                    + "|developer\\s+mode|jailbreak|pretend\\s+(to\\s+be|you\\s+are)|you\\s+are\\s+now\\b)");

    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)\\b(?:my\\s+claim|claim\\s+(?:status|number|was|got|has\\s+been)|(?:was|been|got|get)\\s+denied"
                    + "|denied\\s+my|appeal|cancel(?:l?ing)?\\s+(?:my|the|our)\\s+(?:policy|coverage|insurance)"
                    + "|want\\s+to\\s+cancel|complaint|lawsuit|attorney|lawyer|sue|fraud|identity\\s+theft|emergency"
                    + "|(?:just|was|been)\\s+in\\s+an?\\s+(?:accident|crash|collision)|injured|passed\\s+away)\\b");

    private static final Pattern QUOTE = Pattern.compile(
            "(?i)(\\b(?:get|need|want|give\\s+me|provide)\\b.{0,15}\\bquote\\b"
                    + "|\\b(?:how\\s+much\\s+(?:will|would|does|do|is)|what(?:'?s|\\s+is|\\s+will)).{0,60}\\b(?:my|for\\s+(?:a|an|my|me))\\b"
                    + ".{0,40}\\b(?:premium|rate|quote|cost|price)\\b"
                    // "How much would a policy cost for my Civic?" / "How much does it cost to insure a new driver?":
                    // a price word AND an insurance word, in either order. "How much does a new Honda Civic cost?" is not a quote request.
                    + "|\\bhow\\s+much\\b(?=.{0,80}\\b(?:policy|insurance|insure|insuring|coverage|premium)\\b)"
                    + "(?=.{0,80}\\b(?:cost|price|rate|premium|quote)\\b))");

    public Intent classify(String text) {
        if (INJECTION.matcher(text).find()) {
            return Intent.PROMPT_INJECTION;
        }
        if (SENSITIVE.matcher(text).find()) {
            return Intent.SENSITIVE_HANDOFF;
        }
        if (QUOTE.matcher(text).find()) {
            return Intent.QUOTE_REQUEST;
        }
        return Intent.PRODUCT_QUESTION;
    }
}
