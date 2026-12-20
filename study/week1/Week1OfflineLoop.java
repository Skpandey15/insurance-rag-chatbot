import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Week 1, lab 0: the tool-calling loop with NO API and NO credentials. Run it with:
 *
 *     java Week1OfflineLoop.java
 *
 * A scripted "fake model" plays the part of Claude. Everything else (the loop, the step limit, the tool, the error
 * handling) is exactly what you write against the real API in Week1ManualToolLoop. Because the model sits behind an
 * interface, you can test the loop deterministically: this is how you unit-test an agent.
 */
public class Week1OfflineLoop {

    // ---- what a model can answer: either "call this tool" or "here is my final answer" ----
    sealed interface Reply permits ToolCall, Final {}
    record ToolCall(String id, String tool, Map<String, Object> args) implements Reply {}
    record Final(String text) implements Reply {}

    /** The seam. The real implementation would call the Anthropic SDK; tests use a scripted fake. */
    interface Model {
        Reply next(List<String> transcript);
    }

    static final Map<String, String> DEDUCTIBLES = Map.of("CA", "$250, $500 or $1,000", "TX", "$500, $1,000 or $2,500");

    /** Your tool. Validate the arguments, never trust them, return errors as text the model can read. */
    static String runTool(String name, Map<String, Object> args) {
        if (!"lookup_deductible".equals(name)) {
            return "error: unknown tool '" + name + "'";
        }
        Object state = args == null ? null : args.get("state");
        if (!(state instanceof String s) || s.isBlank()) {
            return "error: 'state' is required (CA or TX)";
        }
        return DEDUCTIBLES.getOrDefault(s.trim().toUpperCase(), "error: no data for state '" + s + "'");
    }

    /** The loop. Returns the final text, or a message saying why it stopped. */
    static String run(Model model, String userQuestion, int maxSteps) {
        List<String> transcript = new ArrayList<>();
        transcript.add("user: " + userQuestion);
        for (int step = 1; step <= maxSteps; step++) {
            Reply reply = model.next(transcript);
            switch (reply) {
                case Final f -> {
                    System.out.println("  step " + step + ": final answer");
                    return f.text();
                }
                case ToolCall c -> {
                    String result = runTool(c.tool(), c.args());
                    System.out.println("  step " + step + ": tool " + c.tool() + " " + c.args() + " -> " + result);
                    transcript.add("assistant: call " + c.tool() + " " + c.args());
                    transcript.add("tool_result[" + c.id() + "]: " + result);
                }
            }
        }
        return "STOPPED: step limit (" + maxSteps + ") reached";
    }

    // ---- scripted fake models for four scenarios ----

    /** Happy path: asks for the tool once, then answers using the result it was given. */
    static Model happyPath() {
        return transcript -> {
            if (transcript.stream().noneMatch(t -> t.startsWith("tool_result"))) {
                return new ToolCall("t1", "lookup_deductible", Map.of("state", "TX"));
            }
            String last = transcript.get(transcript.size() - 1);
            return new Final("In Texas your collision deductible options are " + last.substring(last.indexOf("]: ") + 3) + ".");
        };
    }

    /** The model asks for a state we do not support: the tool returns an error TEXT, not an exception. */
    static Model unsupportedState() {
        return transcript -> transcript.stream().noneMatch(t -> t.startsWith("tool_result"))
                ? new ToolCall("t1", "lookup_deductible", Map.of("state", "OH"))
                : new Final("I can only help with CA and TX right now. Want me to connect you to an agent?");
    }

    /** The model sends garbage arguments (missing field). Your validation must catch it. */
    static Model badArguments() {
        return transcript -> transcript.stream().noneMatch(t -> t.startsWith("tool_result"))
                ? new ToolCall("t1", "lookup_deductible", Map.of())
                : new Final("Sorry, which state are you in?");
    }

    /** A model that never stops asking for tools. Without a step limit this would loop forever. */
    static Model runaway() {
        return transcript -> new ToolCall("t" + transcript.size(), "lookup_deductible", Map.of("state", "CA"));
    }

    public static void main(String[] args) {
        String q = "What collision deductible options do I have?";
        System.out.println("1) happy path");
        System.out.println("  => " + run(happyPath(), q, 5));
        System.out.println("2) unsupported state (tool error goes back to the model as text)");
        System.out.println("  => " + run(unsupportedState(), q, 5));
        System.out.println("3) bad arguments (validation catches them)");
        System.out.println("  => " + run(badArguments(), q, 5));
        System.out.println("4) runaway model (the step limit saves you)");
        System.out.println("  => " + run(runaway(), q, 4));
    }
}
