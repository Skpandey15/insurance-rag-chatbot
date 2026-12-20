import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.helpers.BetaToolRunner;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.fasterxml.jackson.annotation.JsonClassDescription;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import java.util.Map;
import java.util.function.Supplier;

public class Week1ToolDemo {

    @JsonClassDescription("Look up the collision deductible options for a US state")
    static class LookupDeductible implements Supplier<String> {
        @JsonPropertyDescription("Two-letter state code, CA or TX")
        public String state;

        private static final Map<String, String> DEDUCTIBLES = Map.of(
                "CA", "$250, $500 or $1,000",
                "TX", "$500, $1,000 or $2,500");

        @Override
        public String get() {
            String key = state == null ? "" : state.trim().toUpperCase();
            return DEDUCTIBLES.getOrDefault(key, "No data for state '" + state + "'");
        }
    }

    public static void main(String[] args) {
        AnthropicClient client = AnthropicOkHttpClient.fromEnv();
        BetaToolRunner runner = client.beta().messages().toolRunner(
                MessageCreateParams.builder()
                        .model("claude-opus-5-5")
                        .maxTokens(2000L)
                        .addTool(LookupDeductible.class)
                        .addUserMessage("What collision deductible options do I have in Texas?")
                        .build());
        for (BetaMessage message : runner) {
            message.content().forEach(block -> block.text().ifPresent(t -> System.out.println(t.text())));
        }
    }
}
