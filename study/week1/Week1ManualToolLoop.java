import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Week 1, lab 3: function calling with the loop written BY HAND, so nothing is hidden. This is the seed of every agent.
 * Needs credentials. Compiled by the author, not run live.
 *
 * The model never runs code. It answers "I want to call lookup_deductible with {state: TX}" (stop reason tool_use).
 * We run it, send the result back as a tool_result, and the model continues, until it stops for a different reason.
 */
public class Week1ManualToolLoop {

    static final int MAX_STEPS = 5; // a loop without a limit is a bug waiting for a bill

    static final Map<String, String> DEDUCTIBLES = Map.of("CA", "$250, $500 or $1,000", "TX", "$500, $1,000 or $2,500");

    /** YOUR code. Validate arguments, never trust them, and return errors as text the model can read. */
    @SuppressWarnings("unchecked")
    static String runTool(String name, JsonValue rawInput) {
        if (!"lookup_deductible".equals(name)) {
            return "error: unknown tool '" + name + "'";
        }
        Map<String, Object> input = rawInput.convert(Map.class);
        Object state = input == null ? null : input.get("state");
        if (!(state instanceof String s) || s.isBlank()) {
            return "error: 'state' is required (CA or TX)";
        }
        return DEDUCTIBLES.getOrDefault(s.trim().toUpperCase(), "error: no data for state '" + s + "'");
    }

    public static void main(String[] args) {
        AnthropicClient client = AnthropicOkHttpClient.fromEnv();

        // The model sees ONLY this description: it is the tool's whole documentation.
        Tool lookup = Tool.builder()
                .name("lookup_deductible")
                .description("Collision deductible options (in US dollars) for one state. Use it for any question about "
                        + "collision deductibles. Supports CA and TX only.")
                .inputSchema(Tool.InputSchema.builder()
                        .properties(Tool.InputSchema.Properties.builder()
                                .putAdditionalProperty("state", JsonValue.from(Map.of(
                                        "type", "string",
                                        "description", "Two-letter US state code, for example TX")))
                                .build())
                        .required(List.of("state"))
                        .build())
                .build();

        MessageCreateParams.Builder request = MessageCreateParams.builder()
                .model("claude-opus-5-5")
                .maxTokens(2000L)
                .addTool(lookup)
                .addUserMessage("What collision deductible options do I have in Texas?");

        for (int step = 1; step <= MAX_STEPS; step++) {
            Message response = client.messages().create(request.build());
            System.out.println("step " + step + ": stop=" + response.stopReason().orElse(null)
                    + " tokens in/out=" + response.usage().inputTokens() + "/" + response.usage().outputTokens());

            // The whole assistant turn goes back in the history: its tool_use blocks, and any thinking blocks too.
            // Rebuilding the turn from just the text would break the tool_result pairing.
            request.addMessage(response);

            if (response.stopReason().map(StopReason.REFUSAL::equals).orElse(false)) {
                System.out.println("stopped: the model refused this request (stop reason 'refusal')");
                return;
            }
            if (response.stopReason().map(StopReason.MAX_TOKENS::equals).orElse(false)) {
                System.out.println("warning: cut off at max_tokens, the answer may be incomplete");
            }
            if (!response.stopReason().map(StopReason.TOOL_USE::equals).orElse(false)) {
                response.content().stream().flatMap(b -> b.text().stream()).forEach(t -> System.out.println(t.text()));
                return;
            }

            List<ContentBlockParam> results = new ArrayList<>();
            for (ContentBlock block : response.content()) {
                block.toolUse().ifPresent(use -> {
                    String output = runTool(use.name(), use._input());
                    System.out.println("  tool " + use.name() + " " + use._input() + " -> " + output);
                    results.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                            .toolUseId(use.id()) // must match the request id, or the API rejects the turn
                            .content(output)
                            .build()));
                });
            }
            request.addMessage(MessageParam.ofUserOfContentBlockParams(results));
        }
        System.out.println("stopped: step limit (" + MAX_STEPS + ") reached");
    }
}
