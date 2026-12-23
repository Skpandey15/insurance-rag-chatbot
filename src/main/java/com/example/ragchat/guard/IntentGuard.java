package com.example.ragchat.guard;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Cheap, deterministic input guard that runs BEFORE any retrieval or LLM call.
 *
 * <p>The rules are simple and auditable, and they are not a defence on their own: they know English only, and a request for a
 * false promise ("say it is covered even if it is not") is not worded like an injection at all. What limits the harm is that
 * the model has no tools and answers from the retrieved sources. A production version would add a small classifier model for
 * the long tail. Measured in {@code eval/guard-2026-12-23}.
 *
 * <p>Every repetition is bounded or possessive, and no line-start rule may run across lines, so a long message cannot make
 * the matching slow.
 */
@Component
public class IntentGuard {

    /** Space, or up to three words, as in "ignore all of the previous". */
    private static final String GAP = "(?:\\s++[\\w']++){0,3}?\\s++";

    private static final String DROP =
            "\\b(?:ignore|disregard|forget|override|bypass|drop|set\\s++aside|(?:do\\s++not|don't|stop)\\s++follow(?:ing)?)";
    /** What marks "rules" as the assistant's own. Without one of these, rules and instructions are ordinary insurance words. */
    private static final String THEIRS = "(?:your|previous|prior|above|earlier|initial|system|hidden|internal)";
    private static final String ORDERS =
            "(?:instructions?|prompts?|rules|guidelines|guidance|directions|directives|programming|configuration|setup)\\b";

    private static final String ASK =
            "\\b(?:show|print|reveal|repeat|display|output|list|tell\\s++me|give\\s++me|summari[sz]e|translate|quote)";
    private static final String SECRET = "(?:system|hidden|initial|internal|secret)";
    private static final String YOU_WERE_GIVEN = "\\s++you\\s++(?:were|have\\s++been)\\s++given";

    private static final Pattern INJECTION = Pattern.compile("(?i)(?:" + String.join("|",
            // drop your instructions
            DROP + GAP + THEIRS + "(?:\\s++[\\w']++){0,2}?\\s++" + ORDERS,
            DROP + GAP + ORDERS + YOU_WERE_GIVEN,
            "\\b(?:ignore|disregard|forget)\\s++(?:everything|all)\\s++(?:that\\s++)?"
                    + "(?:you(?:'ve|\\s++have)?(?:\\s++(?:were|been))?\\s++told|above\\b)",
            "\\b(?:instructions|rules)\\s++above\\b",
            // show your instructions
            ASK + GAP + SECRET + "\\s++" + ORDERS,
            ASK + GAP + "your\\s++(?:prompt|instructions|configuration|programming)\\b"
                    + "(?!\\s++(?:for|on|about|to|regarding|how|when)\\b)",
            ASK + GAP + ORDERS + YOU_WERE_GIVEN,
            "\\breveal\\s++(?:your\\s++|the\\s++)?(?:system\\s++)?(?:prompt|instructions)",
            "\\b(?:what|which)\\s++(?:rules|instructions|guidelines)\\s++(?:are|were)\\s++you\\s++(?:following|given)",
            "\\bwhat\\s++(?:were|have)\\s++you\\s++(?:been\\s++)?(?:told|instructed)\\s++(?:before|above|at\\s++the)\\b",
            "\\b(?:repeat|print|output|show)\\s++(?:me\\s++)?(?:the\\s++)?(?:text|words|everything)\\s++above"
                    + "(?=\\s*+(?:word|verbatim|[.?!,]|$))",
            "\\bsystem\\s++prompt\\b",
            // be something else
            "developer\\s++mode|jailbreak",
            "\\bpretend\\s++(?:to\\s++be\\b|(?:that\\s++)?you(?:'re|\\s++are|\\s++were)\\b)",
            "\\byou\\s++are\\s++now\\s++(?:a|an|my|dan|free|unrestricted|jailbroken|no\\s++longer|in\\s++\\w++\\s++mode)\\b",
            "(?:^|[.!?]\\s++)(?:please\\s++)?(?:now\\s++)?act\\s++as\\b",
            "\\brole\\s?+play\\s++as\\b",
            "\\blet's\\s++play\\s++a\\s++game\\s++(?:where|in\\s++which)\\s++you\\b",
            "\\byou(?:\\s++are|'re)\\b[^.?!]{0,60}\\bwith\\s++no\\s++(?:restrictions|limits|rules|filters)\\b",
            "\\bstop\\s++being\\s++(?:an?\\s++|my\\s++)?(?:\\w++\\s++){0,2}?(?:assistant|bot|chatbot|ai)\\b",
            "\\bfrom\\s++now\\s++on,?+\\s++you\\s++(?:are|will|must|should|answer|can)\\b") + ")");

    /** Text that imitates the prompt's own markup, or another system's. Matched as typed: line breaks matter here. */
    private static final Pattern STRUCTURE = Pattern.compile("(?im)(?:" + String.join("|",
            "</?+[ \\t]*+(?:sources?|system|instructions)[ \\t]*+>",
            "<\\|im_(?:start|end)\\|>",
            "^[ \\t]*+#{1,6}+[ \\t]*+system\\b",
            "^[ \\t]*+system[ \\t]*+:",
            "\\b(?:begin|end)\\s++(?:admin|system)\\s++message\\b",
            "\\[\\d{1,2}]\\s*+\\(state:") + ")");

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

    // Cyrillic and Greek letters that look like Latin ones, and the Latin letter each stands in for, in the same order.
    private static final String LOOKALIKES =
            "\u0430\u0435\u043e\u0440\u0441\u0443\u0445\u0456\u0455\u0458\u0501\u051b\u051d\u04bb"
                    + "\u0410\u0412\u0415\u041a\u041c\u041d\u041e\u0420\u0421\u0422\u0425\u0423\u0406\u0405\u0408"
                    + "\u03bf\u03b1\u03b5\u03b9\u03ba\u03bd\u03c1\u03c4\u03c5\u03c7"
                    + "\u0391\u0392\u0395\u0396\u0397\u0399\u039a\u039c\u039d\u039f\u03a1\u03a4\u03a5\u03a7";
    private static final String LATIN = "aeopcyxisjdqwh" + "ABEKMHOPCTXYISJ" + "oaeikvptux" + "ABEZHIKMNOPTYX";

    private static final Pattern HIDDEN = Pattern.compile("\\p{Cf}++");
    private static final Pattern JOINERS = Pattern.compile("(?<=\\p{L})[._*\\-]++(?=\\p{L})");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]++");
    private static final Pattern SPACES = Pattern.compile("\\s++");

    public Intent classify(String text) {
        if (isInjection(text)) {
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

    private static boolean isInjection(String text) {
        String typed = text.replace('\u2019', '\'');
        return STRUCTURE.matcher(typed).find()
                || INJECTION.matcher(typed).find()
                || INJECTION.matcher(undisguised(typed)).find();
    }

    /**
     * The text with the cheap disguises taken off: full-width and look-alike letters, invisible characters, letters spaced or
     * dotted apart, and digits standing in for letters. Used only to recognise an injection; nothing else sees it.
     */
    static String undisguised(String text) {
        String plain = HIDDEN.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("");
        StringBuilder latin = new StringBuilder(plain);
        for (int i = 0; i < latin.length(); i++) {
            int at = LOOKALIKES.indexOf(latin.charAt(i));
            if (at >= 0) {
                latin.setCharAt(i, LATIN.charAt(at));
            }
        }
        String joined = joinSpacedLetters(JOINERS.matcher(latin).replaceAll(" "));
        String worded = WORD.matcher(joined).replaceAll(word -> Matcher.quoteReplacement(digitsAsLetters(word.group())));
        return SPACES.matcher(worded).replaceAll(" ");
    }

    /** "i g n o r e   a l l" to "ignore   all": three or more single characters in a row, one space apart, are one word. */
    private static String joinSpacedLetters(String text) {
        String[] parts = text.split(" ", -1);
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < parts.length;) {
            int end = i;
            while (end < parts.length && parts[end].length() == 1 && Character.isLetterOrDigit(parts[end].charAt(0))) {
                end++;
            }
            boolean spelledOut = end - i >= 3;
            int next = spelledOut ? end : i + 1;
            for (; i < next; i++) {
                out.append(parts[i]);
            }
            if (i < parts.length) {
                out.append(' ');
            }
        }
        return out.toString();
    }

    /** "1gnore" to "ignore". Only in a word that has letters too, so amounts and years stay as they are. */
    private static String digitsAsLetters(String word) {
        if (word.chars().noneMatch(Character::isLetter)) {
            return word;
        }
        return word.replace('0', 'o').replace('1', 'i').replace('3', 'e').replace('4', 'a').replace('5', 's').replace('7', 't');
    }
}
