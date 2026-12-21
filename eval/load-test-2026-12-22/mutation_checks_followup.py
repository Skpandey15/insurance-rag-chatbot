#!/usr/bin/env python3
"""Mutation check for the 2026-12-22 follow-up commit (queue wait 1000 ms, negative limit refused, feedback on unstored answers):
break each new behaviour on purpose, run the tests that cover it, record which fail. Same method and runner as mutation_checks.py.

Run from the project root, with the follow-up commit committed (it edits tracked files and restores them with `git checkout`):
    python3 -I eval/load-test-2026-12-22/mutation_checks_followup.py
"""
import importlib.util, os, sys

here = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("mutation_checks", os.path.join(here, "mutation_checks.py"))
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)

L = "src/main/java/com/example/ragchat/config/LimitsProperties.java"
Y = "src/main/resources/application.yml"
H = "src/main/resources/static/index.html"

base.TESTS = "AdmissionConfigTest,ChatPageFeedbackTest,ChatAdmissionTest,ChatAdmissionHttpTest"
base.RESULT = "mutation_checks_followup_result.txt"
base.MUTATIONS = [
    ("N01 negative limit accepted", L, "if (maxConcurrentChats < 0) {", "if (maxConcurrentChats < -1000000) {",
     "the check is removed: -1 starts the application with the gate silently off"),
    ("N02 zero refused too", L, "if (maxConcurrentChats < 0) {", "if (maxConcurrentChats <= 0) {",
     "0 loses its documented meaning (no limit)"),
    ("N03 message no longer names the setting", L, '"app.limits.max-concurrent-chats is " + maxConcurrentChats',
     '"the value is " + maxConcurrentChats', "the error does not say which setting to fix"),
    ("N04 built-in default back to 250", L, '@DefaultValue("1000") int chatQueueWaitMillis', '@DefaultValue("250") int chatQueueWaitMillis',
     "a deployment that does not set the value gets 250 ms, not what application.yml says"),
    ("N05 shipped wait back to 250", Y, "chat-queue-wait-millis: 1000", "chat-queue-wait-millis: 250",
     "the owner's choice is reverted"),
    ("N06 wait raised past the pool timeout", Y, "chat-queue-wait-millis: 1000", "chat-queue-wait-millis: 5000",
     "a wait longer than a pool wait would have been"),
    ("N07 feedback offered on unstored answers", H, "if (r.stored !== false) {\n    const fb", "if (true) {\n    const fb",
     "the buttons are shown on an answer that has no message row"),
    ("N08 thanks without checking the response", H, "          if (!resp.ok) throw new Error('HTTP ' + resp.status);   // thank the customer only when the server stored it\n", "",
     "a refused feedback call is still thanked"),
    ("N09 failure not shown", H, "          note.textContent = ' Could not save your feedback, please try again.';\n", "",
     "a failed feedback call is silent"),
]
base.main()
