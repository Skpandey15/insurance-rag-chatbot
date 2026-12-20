package com.example.ragchat.chat;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Lets a state or product named IN THE QUESTION win over the one selected in the profile.
 *
 * <p>Found in the live Claude run: with the profile on CA, "In Texas, what collision deductible options are there?" was
 * filtered to California documents and answered "I don't have information on Texas", although the Texas document exists.
 * The customer's words are the better signal of what they want to know right now.
 *
 * <p>Rules, per dimension (state, product):
 * <ul>
 *   <li>exactly one is named -> use it instead of the profile value;
 *   <li>none -> keep the profile value;
 *   <li>two or more ("Texas or California?") -> drop the filter, so documents for all of them are searched and the
 *       answer prompt can say which state each applies to.
 * </ul>
 * Only explicit names count ("Texas", "TX", "renters", "homeowners", "auto insurance"). A bare "car" or "home" does not,
 * because "my car is in my home garage" is not a product choice. The override applies to this question only; the
 * profile is not changed.
 */
public final class QuestionScope {

    public record Scope(String state, String product) {}

    private static final Pattern TEXAS = Pattern.compile("\\b(?:[Tt]exas|TX)\\b");
    private static final Pattern CALIFORNIA = Pattern.compile("\\b(?:[Cc]alifornia|CA)\\b");

    private static final Pattern RENTERS = Pattern.compile("(?i)\\brenter(?:'?s)?\\b");
    private static final Pattern HOME = Pattern.compile("(?i)\\bhomeowner(?:'?s)?\\b|\\bhome\\s+(?:insurance|policy|coverage)\\b");
    private static final Pattern AUTO = Pattern.compile("(?i)\\bauto\\s+(?:insurance|policy|coverage)\\b|\\bcar\\s+insurance\\b|\\bautomobile\\b");

    private QuestionScope() {}

    public static Scope resolve(String question, String profileState, String profileProduct) {
        Set<String> states = new LinkedHashSet<>();
        if (TEXAS.matcher(question).find()) states.add("TX");
        if (CALIFORNIA.matcher(question).find()) states.add("CA");

        Set<String> products = new LinkedHashSet<>();
        if (RENTERS.matcher(question).find()) products.add("renters");
        if (HOME.matcher(question).find()) products.add("home");
        if (AUTO.matcher(question).find()) products.add("auto");

        return new Scope(pick(states, profileState), pick(products, profileProduct));
    }

    private static String pick(Set<String> named, String profileValue) {
        if (named.isEmpty()) {
            return profileValue;
        }
        return named.size() == 1 ? named.iterator().next() : null;
    }
}
