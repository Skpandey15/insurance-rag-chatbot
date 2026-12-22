"""Breaks the request-id code one way at a time and checks that the tests notice. Run from the project root."""
import pathlib, subprocess
W = "src/main/java/com/example/ragchat/web/"
MUTATIONS = {
    "the worker thread gets no log context": (W + "RequestDeadline.java", "Supplier<T> logged = inCallersLogContext(work);", "Supplier<T> logged = work;"),
    "the filter skips the async dispatch": (W + "RequestIdFilter.java", "shouldNotFilterAsyncDispatch() {\n        return false;", "shouldNotFilterAsyncDispatch() {\n        return true;"),
    "whatever the caller sends is logged": (W + "RequestIdFilter.java", "supplied != null && ACCEPTABLE.matcher(supplied).matches()", "supplied != null"),
    "the id stays on the thread": (W + "RequestIdFilter.java", "MDC.remove(LOG_KEY);", ""),
    "the caller is not told the id": (W + "RequestIdFilter.java", "response.setHeader(HEADER, id);", ""),
    "the answer line drops the message id": ("src/main/java/com/example/ragchat/chat/ChatService.java", "conversation={} message={}", "conversation={}"),
}
for name, (path, old, new) in MUTATIONS.items():
    f = pathlib.Path(path); original = f.read_text()
    assert original.count(old) == 1, name
    try:
        f.write_text(original.replace(old, new))
        r = subprocess.run(["./mvnw", "-o", "-B", "-q", "test", "-Dtest=RequestId*Test,ChatServiceMetricsTest",
                            "-Dsurefire.failIfNoSpecifiedTests=false"], capture_output=True, text=True, timeout=600)
        caught = r.returncode != 0 and "Tests run:" in r.stdout and "COMPILATION ERROR" not in r.stdout
        print(f"{'caught' if caught else 'NOT CAUGHT'}: {name}", flush=True)
    finally:
        f.write_text(original)
