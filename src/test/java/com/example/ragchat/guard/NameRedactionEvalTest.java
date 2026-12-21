package com.example.ragchat.guard;

import com.sun.management.OperatingSystemMXBean;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * MEASURES the name model; asserts nothing about the numbers. Skipped unless the model files are present and {@code -Dner.eval=true}:
 *
 * <pre>./mvnw -B test -Dtest=NameRedactionEvalTest -Dner.eval=true -Dner.eval.out=eval/ner-2026-12-21/report.txt</pre>
 *
 * <p>All names are made up from two lists of common first names and surnames of several origins; all sentences are written for this test.
 * No real person's data and no Allstate text. The numbers describe THIS synthetic set, which is far tidier than real customer text.
 */
class NameRedactionEvalTest {

    private static final String MODEL_DIR = "models/xenova-bert-base-ner";

    private static final String[] FIRST = {"John", "Maria", "Wei", "Aisha", "Olu", "Priya", "Mohammed", "Ivan", "Fatima", "Kenji", "Sofia", "Carlos",
            "Ngozi", "Dmitri", "Yuki", "Hassan", "Lakshmi", "Pedro", "Anya", "Jamal", "Emily", "Robert", "Linda", "David", "Sarah", "Michael", "Jessica",
            "Thomas", "Amara", "Liam", "Chloe", "Omar", "Elena", "Tariq", "Grace", "Hiroshi", "Nadia", "Samuel", "Rosa", "Viktor"};
    private static final String[] LAST = {"Smith", "Garcia", "Chen", "Khan", "Adeyemi", "Patel", "Ali", "Petrov", "Hussain", "Tanaka", "Rossi", "Hernandez",
            "Okafor", "Ivanov", "Nguyen", "Haddad", "Singh", "Kim", "Silva", "Mueller", "Dubois", "Cohen", "Begum", "Abdi", "Okonkwo", "Yamamoto", "Johnson",
            "Williams", "Brown", "Jones", "Miller", "Davis", "Wilson", "Anderson", "Taylor", "Moore", "Jackson", "Martin", "Lee", "Thompson"};

    /** Less common names, to see whether the model only knows the names that are everywhere in its training text. */
    private static final String[] RARE_FIRST = {"Thandiwe", "Oluwaseun", "Xiomara", "Bartholomew", "Saoirse", "Zbigniew", "Ravindranath", "Eilidh", "Nkechi",
            "Cormac", "Lucjan", "Ifeoma", "Tavish", "Sunniva", "Kwabena", "Anneliese", "Dagmar", "Jaroslav", "Mihaela", "Tendai"};
    private static final String[] RARE_LAST = {"Ndlovu", "Adebayo", "Quispe", "Featherstonehaugh", "Balasubramanian", "Zielinski", "Papadopoulos", "Abernathy",
            "Mwangi", "Szymanski", "Delacroix", "Oyelaran", "Brannigan", "Kowalczyk", "Vandenberghe", "Iyengar", "Castellanos", "Pretorius", "Haugen", "Rutendo"};

    /** {N} is where the name goes. Ordinary questions a customer might type, some with other details around the name. */
    private static final String[] TEMPLATES = {
            "My name is {N} and I need to file a claim for my car.",
            "Hi, this is {N}. Can you tell me what my deductible is?",
            "{N} was driving when the accident happened last Friday.",
            "I am calling on behalf of {N}, the policyholder.",
            "Can you check whether the policy of {N} covers hail damage?",
            "My husband {N} is also a driver on the policy.",
            "Please add {N} as a driver to my auto policy.",
            "The other driver, {N}, gave me an insurance number.",
            "Who is the adjuster, {N}, and when will he call me?",
            "I want to cancel the policy for {N} effective next month.",
            "Regarding the claim filed by {N}: what documents are needed?",
            "My daughter {N} just got her license. Will my premium go up?",
            "Is {N} covered if they drive my car?",
            "{N} here, I have a question about roadside assistance.",
            "Our agent {N} said the water damage would be covered.",
            "Does the policy pay for {N}'s rental car after the accident?",
            "Thank you for the quote, {N}. How do I pay the first premium?",
            "I rear-ended a truck and the owner, {N}, wants my details.",
            "Please update the mailing address for {N} on the home policy.",
            "A witness named {N} saw the whole thing at the intersection.",
            "What happens to my no-claims discount if {N} causes a crash?",
            "Policyholder: {N}. Question: is flood damage to the garage covered?",
            "I was referred to you by {N} from the claims team.",
            "Could {N} be removed from the policy now that they moved out?",
            "My neighbour {N} says his roof claim was paid in two weeks.",
            "We rented a car and {N} signed the agreement. Are we covered?",
            "Tell me how a total loss is calculated for the car owned by {N}.",
            "{N} would like to know whether windshield repair needs a deductible.",
            "I am writing about the stolen bicycle of my son {N}; is it covered under renters insurance?",
            "Please send the claim status to {N} by email."};

    /** Questions with no person in them but with capitalised words that look like names to a careless model. */
    private static final String[] NO_NAME = {
            "Does Allstate or Geico offer cheaper rates in Ohio?", "Is damage from Hurricane Ian covered under a Florida homeowners policy?",
            "Do I need Medicare Part B if I already have a private plan?", "Is a Tesla Model 3 more expensive to insure than a Honda Civic?",
            "What does the Texas Department of Insurance say about total loss?", "Can I drive my Ford Mustang in Canada with my US policy?",
            "Will State Farm cover a tree that fell on my Toyota Camry?", "Is Uber driving covered by my personal auto insurance?",
            "My claim was filed on Tuesday, March 3. When will I hear back?", "Does the policy cover a trip from New York to San Francisco?",
            "What is the difference between Collision and Comprehensive coverage?", "Is Liability coverage required in California and Nevada?",
            "Can I get Gap insurance on a leased Nissan Altima?", "Does my Renters policy cover a laptop stolen from a hotel in Chicago?",
            "How does the Good Driver discount work in Georgia?", "What is the Federal Flood Insurance Program and does it cover basements?",
            "Is Roadside Assistance included with the Platinum plan?", "Does Progressive cover rental cars from Hertz or Enterprise?",
            "I live in Washington state; is earthquake damage excluded?", "Will my premium go up after a speeding ticket in Virginia?",
            "What does Personal Injury Protection pay for in Florida?", "Can I add my Harley Davidson to the policy?",
            "Is the Smith Act mentioned anywhere in my policy documents?", "How does an Umbrella policy work with my Auto policy?",
            "Does the Home Warranty from American Home Shield overlap with my policy?", "Is a pickup truck like the Chevrolet Silverado in a higher rating class?",
            "Where do I send the Proof of Loss form?", "Is Sunday delivery of the claim check possible?",
            "Does Hawaii require uninsured motorist coverage?", "What is the Declarations Page and where can I find it?"};

    private final StringBuilder report = new StringBuilder();

    private void say(String s) {
        report.append(s).append('\n');
        System.out.println(s);
    }

    @Test
    void measure() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("ner.eval"), "set -Dner.eval=true to run the name-model evaluation");
        Assumptions.assumeTrue(Files.isRegularFile(Path.of(MODEL_DIR, "model_quantized.onnx")), "the model is not downloaded (scripts/fetch-ner-model.sh)");
        say("# Name redaction: what the model finds, what it wrongly flags, what it costs");
        say("Machine: " + Runtime.getRuntime().availableProcessors() + " CPUs visible to the JVM, Java " + System.getProperty("java.version") + ", ONNX Runtime threads per text as stated.");
        say("");
        try (OnnxNameTagger tagger = new OnnxNameTagger(MODEL_DIR, 1, new SimpleMeterRegistry());
                OnnxNameTagger plain = new OnnxNameTagger(MODEL_DIR, 1, new SimpleMeterRegistry(), false)) {
            PiiRedactor redactor = new PiiRedactor(tagger);
            PiiRedactor withoutRewrite = new PiiRedactor(plain);
            recall(redactor, withoutRewrite);
            falsePositives(redactor, withoutRewrite);
            cost();
        }
        String out = System.getProperty("ner.eval.out");
        if (out != null && !out.isBlank()) {
            Files.createDirectories(Path.of(out).toAbsolutePath().getParent());
            Files.writeString(Path.of(out), report.toString());
        }
    }

    // ---------------------------------------------------------------- recall

    private record Case(String text, List<String> nameWords) {}

    private static String name(Random r, String variant, List<String> words) {
        String first = FIRST[r.nextInt(FIRST.length)];
        String last = LAST[r.nextInt(LAST.length)];
        words.clear();
        switch (variant) {
            case "LAST_FIRST" -> {
                words.addAll(List.of(last, first));
                return last + ", " + first;
            }
            case "FIRST_ONLY" -> {
                words.add(first);
                return first;
            }
            case "INITIAL_LAST" -> {
                words.add(last);
                return first.charAt(0) + ". " + last;
            }
            case "RARE" -> {
                String f = RARE_FIRST[r.nextInt(RARE_FIRST.length)];
                String l = RARE_LAST[r.nextInt(RARE_LAST.length)];
                words.addAll(List.of(f, l));
                return f + " " + l;
            }
            case "TITLE_LAST" -> {
                words.add(last);
                return (r.nextBoolean() ? "Mr. " : "Mrs. ") + last;
            }
            default -> {
                words.addAll(List.of(first, last));
                return first + " " + last;
            }
        }
    }

    private void recall(PiiRedactor redactor, PiiRedactor withoutRewrite) {
        say("## 1. Are names removed? (synthetic names in 30 question templates, 300 samples per row, fixed seed)");
        say("");
        say("A name WORD counts as removed when it no longer appears in the redacted text. 'Whole name removed' = every word of that name is gone.");
        say("");
        say("| Written as | Whole name removed | Name words removed | Whole name removed WITHOUT the case rewrite | Example of what is left |");
        say("|---|---|---|---|---|");
        Map<String, String> variants = new LinkedHashMap<>();
        variants.put("TITLE_CASE", "'John Smith' in a normal sentence");
        variants.put("LOWER_CASE", "the whole message in lower case");
        variants.put("UPPER_CASE", "the whole message in capitals");
        variants.put("RARE", "uncommon names ('Thandiwe Ndlovu')");
        variants.put("LAST_FIRST", "'Smith, John'");
        variants.put("FIRST_ONLY", "'John' alone");
        variants.put("INITIAL_LAST", "'J. Smith'");
        variants.put("TITLE_LAST", "'Mr. Smith' / 'Mrs. Smith'");
        for (var v : variants.entrySet()) {
            Random r = new Random(20261221L + v.getKey().hashCode());
            int whole = 0;
            int wholePlain = 0;
            int words = 0;
            int wordsGone = 0;
            String leak = "";
            int n = 300;
            for (int i = 0; i < n; i++) {
                List<String> nameWords = new ArrayList<>();
                String variant = v.getKey();
                String nameText = name(r, variant.endsWith("CASE") ? "NORMAL" : variant, nameWords);
                String text = TEMPLATES[r.nextInt(TEMPLATES.length)].replace("{N}", nameText);
                if (variant.equals("LOWER_CASE")) {
                    text = text.toLowerCase(Locale.ROOT);
                } else if (variant.equals("UPPER_CASE")) {
                    text = text.toUpperCase(Locale.ROOT);
                }
                String out = redactor.redact(text);
                int gone = 0;
                for (String w : nameWords) {
                    boolean left = containsWord(out, w);
                    words++;
                    if (!left) {
                        gone++;
                        wordsGone++;
                    }
                }
                if (gone == nameWords.size()) {
                    whole++;
                } else if (leak.isEmpty()) {
                    leak = out;
                }
                String outPlain = withoutRewrite.redact(text);
                if (nameWords.stream().noneMatch(w -> containsWord(outPlain, w))) {
                    wholePlain++;
                }
            }
            say(String.format("| %s | %d / %d (%.1f %%) | %.1f %% | %d / %d (%.1f %%) | %s |", v.getValue(), whole, n, 100.0 * whole / n, 100.0 * wordsGone / words,
                    wholePlain, n, 100.0 * wholePlain / n, leak.isEmpty() ? "-" : "`" + leak.replace("|", "/") + "`"));
        }
        say("");
    }

    // ---------------------------------------------------------------- false positives

    private static boolean containsWord(String text, String word) {
        return java.util.regex.Pattern.compile("(?i)(?<![\\p{L}])" + java.util.regex.Pattern.quote(word) + "(?![\\p{L}])").matcher(text).find();
    }

    private void falsePositives(PiiRedactor redactor, PiiRedactor withoutRewrite) throws IOException {
        say("## 2. Is anything wrongly replaced?");
        say("");
        List<String> golden = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of("eval/golden.tsv"))) {
            if (line.startsWith("#") || line.startsWith("id\t") || line.isBlank()) {
                continue;
            }
            String[] f = line.split("\t");
            if (f.length >= 4) {
                golden.add(f[3]);
            }
        }
        say(flagged("the " + golden.size() + " questions of the golden set (eval/golden.tsv)", golden, redactor));
        say(flagged("the " + NO_NAME.length + " hand-written questions with no person but with capitalised places, companies, car models and terms", Arrays.asList(NO_NAME), redactor));
        List<String> goldenLower = golden.stream().map(q -> q.toLowerCase(Locale.ROOT)).toList();
        List<String> noNameLower = Arrays.stream(NO_NAME).map(q -> q.toLowerCase(Locale.ROOT)).toList();
        List<String> goldenUpper = golden.stream().map(q -> q.toUpperCase(Locale.ROOT)).toList();
        List<String> noNameUpper = Arrays.stream(NO_NAME).map(q -> q.toUpperCase(Locale.ROOT)).toList();
        say("");
        say("The same questions typed in lower case or in capitals (the case rewrite makes the model look at every word as if it were a name candidate):");
        say("");
        say(flagged("golden set, all lower case", goldenLower, redactor));
        say(flagged("hand-written, all lower case", noNameLower, redactor));
        say(flagged("golden set, ALL CAPITALS", goldenUpper, redactor));
        say(flagged("hand-written, ALL CAPITALS", noNameUpper, redactor));
        say(flagged("(without the case rewrite) golden set, all lower case", goldenLower, withoutRewrite));
        say(flagged("(without the case rewrite) hand-written, all lower case", noNameLower, withoutRewrite));
    }

    private String flagged(String label, List<String> questions, PiiRedactor redactor) {
        int flagged = 0;
        StringBuilder examples = new StringBuilder();
        for (String q : questions) {
            String out = redactor.redact(q);
            if (out.contains("[NAME]")) {
                flagged++;
                if (examples.length() < 900) {
                    examples.append("\n  - `").append(out.replace("|", "/")).append('`');
                }
            }
        }
        return String.format("- %s: **%d of %d (%.1f %%)** had something replaced by [NAME].%s", label, flagged, questions.size(), 100.0 * flagged / questions.size(),
                flagged == 0 ? "" : " Examples (after redaction):" + examples);
    }

    // ---------------------------------------------------------------- cost

    private static double processCpuMillis() {
        return ((OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime() / 1e6;
    }

    private static String percentiles(long[] nanos) {
        long[] s = nanos.clone();
        Arrays.sort(s);
        return String.format("%.1f / %.1f / %.1f", s[s.length / 2] / 1e6, s[(int) (s.length * 0.95)] / 1e6, s[(int) (s.length * 0.99)] / 1e6);
    }

    private void cost() throws Exception {
        say("");
        say("## 3. What does it cost?");
        say("");
        List<String> texts = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of("eval/golden.tsv"))) {
            String[] f = line.split("\t");
            if (!line.startsWith("#") && !line.startsWith("id\t") && f.length >= 4) {
                texts.add(f[3]);
            }
        }
        say("Sequential calls over the golden questions (" + texts.size() + " questions, 5 passes after a warm-up pass), one caller. CPU = this process's CPU time per call (all threads, including the native ones).");
        say("");
        say("| ONNX threads per text | median / p95 / p99 ms per question | CPU ms per question |");
        say("|---|---|---|");
        for (int threads : new int[] {1, 2, 4}) {
            try (OnnxNameTagger t = new OnnxNameTagger(MODEL_DIR, threads, new SimpleMeterRegistry())) {
                for (String q : texts) {
                    t.personSpans(q);
                }
                long[] each = new long[texts.size() * 5];
                double cpu0 = processCpuMillis();
                int k = 0;
                for (int pass = 0; pass < 5; pass++) {
                    for (String q : texts) {
                        long t0 = System.nanoTime();
                        t.personSpans(q);
                        each[k++] = System.nanoTime() - t0;
                    }
                }
                say(String.format("| %d | %s | %.1f |", threads, percentiles(each), (processCpuMillis() - cpu0) / each.length));
            }
        }
        say("");
        say("Longer texts, 1 thread (a question is capped at 1,000 characters by `app.chat.max-question-chars`; a feedback comment is cut at 5,000 before redaction):");
        say("");
        say("| Text | median / p95 / p99 ms | CPU ms per text |");
        say("|---|---|---|");
        try (OnnxNameTagger t = new OnnxNameTagger(MODEL_DIR, 1, new SimpleMeterRegistry())) {
            for (int chars : new int[] {1_000, 5_000}) {
                StringBuilder sb = new StringBuilder();
                Random r = new Random(7);
                while (sb.length() < chars) {
                    sb.append(TEMPLATES[r.nextInt(TEMPLATES.length)].replace("{N}", FIRST[r.nextInt(FIRST.length)] + " " + LAST[r.nextInt(LAST.length)])).append(' ');
                }
                String text = sb.substring(0, chars);
                t.personSpans(text);
                long[] each = new long[30];
                double cpu0 = processCpuMillis();
                for (int i = 0; i < each.length; i++) {
                    long t0 = System.nanoTime();
                    t.personSpans(text);
                    each[i] = System.nanoTime() - t0;
                }
                say(String.format("| %,d characters (sentences with names) | %s | %.1f |", chars, percentiles(each), (processCpuMillis() - cpu0) / each.length));
            }
        }
        say("");
        say("Several callers at once, 1 ONNX thread per text, golden questions in a loop for 6 seconds each:");
        say("");
        say("| Concurrent callers | questions per second | CPU ms per question | median ms per question |");
        say("|---|---|---|---|");
        try (OnnxNameTagger t = new OnnxNameTagger(MODEL_DIR, 1, new SimpleMeterRegistry())) {
            for (int callers : new int[] {1, 4, 8, 16}) {
                AtomicLong done = new AtomicLong();
                List<long[]> samples = java.util.Collections.synchronizedList(new ArrayList<>());
                long end = System.nanoTime() + 6_000_000_000L;
                double cpu0 = processCpuMillis();
                long wall0 = System.nanoTime();
                List<Thread> threads = new ArrayList<>();
                for (int c = 0; c < callers; c++) {
                    final int offset = c;
                    Thread th = new Thread(() -> {
                        long[] mine = new long[200_000];
                        int n = 0;
                        int i = offset;
                        while (System.nanoTime() < end && n < mine.length) {
                            long t0 = System.nanoTime();
                            t.personSpans(texts.get(i++ % texts.size()));
                            mine[n++] = System.nanoTime() - t0;
                            done.incrementAndGet();
                        }
                        samples.add(Arrays.copyOf(mine, n));
                    });
                    threads.add(th);
                    th.start();
                }
                for (Thread th : threads) {
                    th.join();
                }
                double wall = (System.nanoTime() - wall0) / 1e9;
                long[] all = samples.stream().flatMapToLong(Arrays::stream).toArray();
                Arrays.sort(all);
                say(String.format("| %d | %.0f | %.1f | %.1f |", callers, done.get() / wall, (processCpuMillis() - cpu0) / done.get(), all[all.length / 2] / 1e6));
            }
        }
    }
}
