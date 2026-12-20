import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.StructuredMessageCreateParams;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import java.util.List;

/**
 * Week 1, lab 2: structured (JSON) output. The SDK derives a JSON schema from a Java record, the API constrains the
 * reply to that schema, and you get a typed object back instead of prose to scrape.
 * Needs credentials. Compiled by the author, not run live.
 */
public class Week1StructuredOutputDemo {

    /** The shape we want back. The descriptions become part of the schema, so they steer the model. */
    record PolicyFacts(
            @JsonPropertyDescription("The coverage this text is about, e.g. collision") String coverage,
            @JsonPropertyDescription("Two-letter US state code, or ALL") String state,
            @JsonPropertyDescription("Deductible choices in whole US dollars, empty if none are stated") List<Integer> deductibleOptionsUsd,
            @JsonPropertyDescription("True if the text says the policy pays for this") boolean covered) {}

    static final String TEXT = """
            Collision coverage pays to repair or replace your vehicle after a crash with another vehicle or object,
            regardless of who is at fault. In California you can choose a collision deductible of $250, $500 or $1,000.
            A lower deductible means a higher premium.
            """;

    public static void main(String[] args) {
        AnthropicClient client = AnthropicOkHttpClient.fromEnv();

        StructuredMessageCreateParams<PolicyFacts> params = MessageCreateParams.builder()
                .model("claude-opus-5-5")
                .maxTokens(2000L) // too small a limit truncates the JSON: always check the stop reason
                .outputConfig(PolicyFacts.class) // schema derived from the record
                .addUserMessage("Extract the policy facts from this text:\n\n" + TEXT)
                .build();

        client.messages().create(params).content().stream()
                .flatMap(block -> block.text().stream())
                .forEach(typed -> {
                    PolicyFacts facts = typed.text(); // already a PolicyFacts, not a String
                    System.out.println(facts);
                    // The schema guarantees the SHAPE, not the TRUTH: still validate what matters to you.
                    if (facts.deductibleOptionsUsd() == null || facts.deductibleOptionsUsd().isEmpty()) {
                        System.out.println("warning: no deductibles extracted");
                    }
                });
    }
}
