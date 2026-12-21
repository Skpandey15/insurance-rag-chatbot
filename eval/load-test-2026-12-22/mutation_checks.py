#!/usr/bin/env python3
"""Mutation check for the overload changes (2026-12-22): break each behaviour on purpose, run the new test classes, and record
which tests fail. A mutation that no test notices would mean a test that proves nothing.

Run from the project root, on a clean checkout of the branch (it edits tracked files and restores them with `git checkout`):
    python3 -I eval/load-test-2026-12-22/mutation_checks.py
Maven runs inside the already-pulled image (the wrapper needs a download), so Docker must be running.
"""
import re, subprocess, sys

ROOT = subprocess.run(["git", "rev-parse", "--show-toplevel"], capture_output=True, text=True, check=True).stdout.strip()
TESTS = ("ChatAdmissionTest,ChatAdmissionInterceptorTest,ChatAdmissionHttpTest,ChatServiceStoreFailureTest,AdmissionConfigTest,"
         "CustomerAccessTest,RateLimitInterceptorTest")
RESULT = "mutation_checks_result.txt"   # the follow-up script (mutation_checks_followup.py) writes its own file
W = "src/main/java/com/example/ragchat/web/"
C = "src/main/java/com/example/ragchat/chat/"

# (name, file, exact old text, new text, what the mutation stands for)
MUTATIONS = [
    ("M01 no real limit", W + "ChatAdmission.java", "new Semaphore(this.limit, true)", "new Semaphore(this.limit + 1000, true)",
     "the semaphore is far larger than the limit: everything is admitted"),
    ("M02 wait ignored", W + "ChatAdmission.java", "slots.tryAcquire(waitNanos, TimeUnit.NANOSECONDS)", "slots.tryAcquire(0, TimeUnit.NANOSECONDS)",
     "a request does not wait for a slot, it is refused at once"),
    ("M03 release not idempotent", W + "ChatAdmission.java", "if (released.compareAndSet(false, true)) {", "if (true) {",
     "a permit released twice frees two slots"),
    ("M04 refusals logged one by one", W + "ChatAdmission.java", "if (now - last >= REPORT_EVERY_NANOS && lastReport.compareAndSet(last, now)) {", "if (true) {",
     "one log line per refused request instead of one per window"),
    ("M05 Retry-After may be 0", W + "ChatAdmission.java", "Math.max(1, retryAfterSeconds)", "Math.max(0, retryAfterSeconds)",
     "Retry-After: 0 would tell clients to retry at once"),
    ("M06 slot never released", W + "ChatAdmissionInterceptor.java", "            p.release();\n", "",
     "afterCompletion forgets to release: every request leaks a slot"),
    ("M07 stream takes a second slot", W + "ChatAdmissionInterceptor.java",
     "        if (req.getAttribute(PERMIT_ATTRIBUTE) != null) {\n            return true;   // the re-dispatch of a streaming request that already holds its slot\n        }\n", "",
     "the async re-dispatch of a stream asks for another slot"),
    ("M08 429 becomes 503", W + "ChatAdmissionInterceptor.java", "res.setStatus(429);", "res.setStatus(503);",
     "overload answered 503 again"),
    ("M09 no Retry-After", W + "ChatAdmissionInterceptor.java",
     'res.setHeader("Retry-After", Integer.toString(admission.retryAfterSeconds()));\n', "",
     "the 429 does not say when to come back"),
    ("M10 message blames the database", W + "ChatAdmissionInterceptor.java", "The service is busy answering other questions right now.",
     "Database unavailable.", "the mislabelling the first load test found"),
    ("M11 GET takes a slot", W + "ChatAdmissionInterceptor.java", 'if (!"POST".equals(req.getMethod())) {', 'if (false) {',
     "every method costs a slot"),
    ("M12 applies to all of /v1", W + "ChatAdmissionConfig.java", '.addPathPatterns("/v1/chat", "/v1/chat/**")', '.addPathPatterns("/v1/**")',
     "feedback and the admin endpoints are limited too"),
    ("M13 applies to /v1/chat/sync only", W + "ChatAdmissionConfig.java", '.addPathPatterns("/v1/chat", "/v1/chat/**")', '.addPathPatterns("/v1/chat/sync")',
     "the streaming endpoint is not limited"),
    ("M14 runs before the caller checks", W + "ChatAdmissionConfig.java", ".order(2)", ".order(0)",
     "a request that would be refused anyway takes a slot first"),
    ("M15 pool back to 10", "src/main/resources/application.yml", "maximum-pool-size: 16", "maximum-pool-size: 10",
     "the pool no longer covers the admitted work"),
    ("M16 pool size unset", "src/main/resources/application.yml", "      maximum-pool-size: 16\n", "",
     "the pool is the unset default again"),
    ("M17 limit raised without the pool", "src/main/resources/application.yml", "max-concurrent-chats: 8", "max-concurrent-chats: 64",
     "somebody raises the limit and forgets the pool"),
    ("M18 admission switched off", "src/main/resources/application.yml", "max-concurrent-chats: 8", "max-concurrent-chats: 0",
     "the shipped configuration has no limit"),
    ("M19 unstored turn not flagged", C + "ChatService.java", "            result = result.notStored();\n", "",
     "a failed save is again invisible to the caller"),
    ("M20 unstored turn not counted", C + "ChatService.java", "            turnsNotStored.increment();\n", "",
     "a failed save is again invisible to the operator"),
    ("M21 session failure only a WARN", C + "ChatService.java", 'log.error("Turn NOT stored: could not save the conversation state',
     'log.warn("Turn NOT stored: could not save the conversation state', "the old WARN-level log for the session save"),
    ("M22 log failure only a WARN", C + "ChatService.java", 'log.error("Turn NOT stored: could not write the conversation log',
     'log.warn("Turn NOT stored: could not write the conversation log', "the old WARN-level log for the conversation log"),
    ("M23 log write skipped after a session failure", C + "ChatService.java",
     "boolean logged = persist(result, plan, state, product, owner);", "boolean logged = sessionSaved && persist(result, plan, state, product, owner);",
     "one failed write skips the other"),
    ("M24 a failed save becomes a thrown error", C + "ChatService.java",
     '''            log.error("Turn NOT stored: could not save the conversation state of {} (a follow-up may lose its context): {}",
                    convId, e.toString());
            return false;''',
     '''            throw e;''', "the 503 alternative: break the commit-switch contract (stored and answered 503 can both happen)"),
]


def sh(cmd, **kw):
    return subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, **kw)


def run_tests():
    r = sh(["docker", "run", "--rm", "-v", ROOT + ":/w", "-v", "ragchat-m2:/root/.m2", "-w", "/w",
            "maven:3.10.2-eclipse-temurin-27", "mvn", "-B", "-ntp", "-Dtest=" + TESTS, "test"])
    out = r.stdout + r.stderr
    if "COMPILATION ERROR" in out:
        return "did not compile", []
    m = re.search(r"Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)\n", out)
    if not m:
        return "no result", []
    failed = sorted(set(re.findall(r"^\[ERROR\]\s+(?:Run \d+: )?(\w+\.\w+)[: ]", out, re.M)))
    return "run %s, failed %s, errors %s" % (m.group(1), m.group(2), m.group(3)), failed


def mutated_files_are_clean():
    """Only the files this script edits matter: an unrelated edit elsewhere (the first run had one, to loadtest.py) is not a restore failure."""
    return not sh(["git", "status", "--porcelain", "--untracked-files=no", "--"] + sorted({m[1] for m in MUTATIONS})).stdout.strip()


def main():
    if not mutated_files_are_clean():
        sys.exit("a file this script mutates has uncommitted changes; commit or discard them first")
    lines = []
    summary, failed = run_tests()
    print("BASELINE (unmodified):", summary, flush=True)
    lines.append("BASELINE (unmodified): " + summary)
    survived = []
    for name, path, old, new, meaning in MUTATIONS:
        full = ROOT + "/" + path
        src = open(full, encoding="utf-8").read()
        if src.count(old) != 1:
            sys.exit("mutation %s: the text to change was found %d times in %s" % (name, src.count(old), path))
        open(full, "w", encoding="utf-8").write(src.replace(old, new))
        try:
            summary, failed = run_tests()
        finally:
            sh(["git", "checkout", "--", path])
        verdict = "INVALID (did not compile)" if summary == "did not compile" else ("CAUGHT" if failed else "SURVIVED")
        if verdict == "SURVIVED":
            survived.append(name)
        print("%-46s %-9s %s" % (name, verdict, summary), flush=True)
        for t in failed[:8]:
            print("      fails: " + t, flush=True)
        lines.append("%s | %s | %s | %s" % (name, meaning, verdict, summary))
        lines.extend("      fails: " + t for t in failed)
    clean = mutated_files_are_clean()
    print("\nrestored: the mutated files equal the committed ones =", clean)
    print("survived:", survived or "none")
    lines.append("restored, the mutated files equal the committed ones: %s" % clean)
    lines.append("survived: %s" % (survived or "none"))
    open(ROOT + "/eval/load-test-2026-12-22/" + RESULT, "w").write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
