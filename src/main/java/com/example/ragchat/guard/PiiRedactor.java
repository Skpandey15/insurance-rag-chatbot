package com.example.ragchat.guard;

import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * PII redaction applied BEFORE text reaches the LLM, the logs or the database (design doc, section 7). Patterns catch the formats;
 * people's names are caught by a small neural model ({@link NameTagger}) when {@code app.redaction.names.enabled} is true (OFF by
 * default, and off in the cluster: see eval/ner-2026-12-21/ for what it finds, what it misses and what it costs).
 *
 * <p>What it covers: SSNs, card numbers, e-mail addresses, policy and claim ids, US phone numbers, dates of birth (only when a
 * birth word such as "born" or "DOB" comes right before the date, so ordinary dates in questions are left alone) and US-style
 * street addresses and PO boxes. With the name model on it also replaces people's names by [NAME]. What it does NOT cover: people's names
 * when the model is off (the default) and many when it is on (see the evaluation), addresses outside the US street format, and a date of
 * birth written without a birth word before it.
 */
@Component
public class PiiRedactor {

    private static final Pattern SSN = Pattern.compile("\\b\\d{3}-\\d{2}-\\d{4}\\b");
    private static final Pattern CARD = Pattern.compile("(?<!\\d)(?:\\d[ -]?){13,16}(?!\\d)");
    // The local part is limited to 64 characters (RFC 5321's maximum) and matched possessively. That is for COST, not for what matches in
    // real mail: without a limit the engine tried every start position inside a long run of letters, digits or dots, ran to the end of the
    // run each time and found no "@": quadratic (a 40,000-character comment took 5 s, 80,000 took 26 s; found 2026-12-21). A lookbehind
    // ("a match can only begin where the run begins") also fixes the cost but would skip an address glued to the end of the previous match
    // ("a@b.cc-d@e.ff"), which this does not; PiiRedactorCostTest compares both against the old pattern. A local part longer than 64
    // characters is not a valid address; the last 64 of it are still redacted.
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]{1,64}+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    // "policy 12345678", "policy number is AB-123456", "claim #998877" - must contain a digit to avoid
    // redacting ordinary words ("policy coverage").
    private static final Pattern POLICY_OR_CLAIM_ID = Pattern.compile(
            "(?i)\\b(policy|claim)\\s*(?:number|no\\.?|#)?\\s*(?:is|:|#)?\\s*((?=[A-Z0-9-]*\\d)[A-Z0-9-]{6,})");
    private static final Pattern PHONE =
            Pattern.compile("(?<!\\d)(?:\\+?1[\\s.-]?)?\\(?\\d{3}\\)?[\\s.-]?\\d{3}[\\s.-]?\\d{4}(?!\\d)");

    private static final String MONTH = "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?"
            + "|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)";
    private static final String DATE = "(?:\\d{1,2}[/.-]\\d{1,2}[/.-](?:\\d{4}|\\d{2})"                        // 03/04/1985, 3-4-85
            + "|\\d{4}-\\d{1,2}-\\d{1,2}"                                                          // 1985-03-04
            + "|" + MONTH + "\\.?\\s+\\d{1,2}(?:st|nd|rd|th)?,?\\s+\\d{4}"                            // March 4, 1985
            + "|\\d{1,2}(?:st|nd|rd|th)?\\s+(?:of\\s+)?" + MONTH + "\\.?,?\\s+\\d{4})";              // 4th of March 1985
    // (Separator written as \\s*(?:[:=(-]\\s*)? and not as \\s*[:=(-]?\\s*: the same text matches, but the second form can split a run of
    // spaces between its two \\s* in every possible way, which was quadratic: "born" + 40,000 spaces took 33 s.)
    // A date is only treated as a birth date when a birth word leads into it ("born on", "DOB:", "date of birth is").
    private static final Pattern DOB = Pattern.compile("(?i)\\b((?:d\\.?o\\.?b\\.?|date\\s+of\\s+birth|birth\\s?date|birthday|born)"
            + "(?:\\s+(?:is|was|on|falls|the)){0,3}\\s*(?:[:=(-]\\s*)?)" + DATE + "\\b");   // "birthday is on", "date of birth was on the"

    // "123 Main Street", "4500 N. Oak Ave Apt 12", optionally followed by ", Springfield, IL 62704". The words between the number
    // and the street word must not be everyday words ("30 days after the Court order" is not an address).
    private static final String NOT_A_STREET_NAME = "(?!(?:of|the|in|to|a|an|on|for|and|or|per|at|by|with|from|than|that|this|these|"
            + "those|after|before|within|over|under|up|off|is|are|was|were|day|days|year|years|month|months|week|weeks|hour|hours|"
            + "mile|miles|feet|foot|driver|drivers|vehicle|vehicles|car|cars|claim|claims|payment|payments|policy|policies|people|"
            + "person|persons|time|times|percent|dollar|dollars|point|points)\\b)";
    private static final String STREET_WORD = "(?:street|st|avenue|ave|road|rd|boulevard|blvd|lane|ln|drive|dr|court|ct|way|place|pl|"
            + "terrace|ter|circle|cir|parkway|pkwy|highway|hwy|trail|trl|square|sq)";
    private static final Pattern STREET_ADDRESS = Pattern.compile("(?i)\\b\\d{1,6}[a-z]?\\s+(?:" + NOT_A_STREET_NAME
            + "[a-z0-9'.-]+\\s+){1,4}?" + STREET_WORD + "\\b\\.?"
            + "(?:,?\\s*(?:(?:apt|apartment|unit|suite|ste)\\b\\.?\\s*#?|#)\\s*(?:[a-z0-9-]*\\d[a-z0-9-]*|[a-z]\\b))?"   // Apt 12, Apt #12, Unit B; not "unit price"
            + "(?:,\\s*[a-z][a-z .'-]*,\\s*[a-z]{2}\\s+\\d{5}(?:-\\d{4})?)?");
    private static final Pattern PO_BOX = Pattern.compile("(?i)\\bP\\.?\\s?O\\.?\\s+Box\\s+\\d+\\b");

    private static final Logger log = LoggerFactory.getLogger(PiiRedactor.class);

    private final NameTagger names;

    /** Patterns only (names are not redacted). */
    public PiiRedactor() {
        this(NameTagger.NONE);
    }

    @Autowired
    public PiiRedactor(NameTagger names) {
        this.names = names;
    }

    public String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String t = SSN.matcher(text).replaceAll("[SSN]");
        t = CARD.matcher(t).replaceAll("[CARD]");
        t = EMAIL.matcher(t).replaceAll("[EMAIL]");
        t = POLICY_OR_CLAIM_ID.matcher(t).replaceAll("$1 [ID]");
        t = PHONE.matcher(t).replaceAll("[PHONE]");
        t = DOB.matcher(t).replaceAll("$1[DOB]");
        t = STREET_ADDRESS.matcher(t).replaceAll("[ADDRESS]");
        t = PO_BOX.matcher(t).replaceAll("[ADDRESS]");
        return names == NameTagger.NONE ? t : redactNames(t);
    }

    /** After the patterns, so an address or an e-mail is already a placeholder and the model sees fewer odd strings. */
    private String redactNames(String text) {
        try {
            List<NameTagger.Span> valid = names.personSpans(text).stream()
                    .filter(s -> s.start() >= 0 && s.end() <= text.length() && s.start() < s.end())   // anything else cannot be applied safely
                    .sorted((a, b) -> Integer.compare(a.start(), b.start()))
                    .toList();
            List<int[]> merged = new java.util.ArrayList<>();      // overlapping spans become one, so no part of a name is left behind
            for (NameTagger.Span s : valid) {
                int[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
                if (last != null && s.start() < last[1]) {
                    last[1] = Math.max(last[1], s.end());
                } else {
                    merged.add(new int[] {s.start(), s.end()});
                }
            }
            StringBuilder out = new StringBuilder(text);
            for (int i = merged.size() - 1; i >= 0; i--) {         // from the end, so the earlier offsets stay valid
                out.replace(merged.get(i)[0], merged.get(i)[1], "[NAME]");
            }
            return out.toString();
        } catch (RuntimeException e) {                       // includes a null answer: the pattern-redacted text is still safer than failing the request
            log.warn("The name recogniser failed; names were not redacted in this text: {}", e.toString());
            return text;
        }
    }
}
