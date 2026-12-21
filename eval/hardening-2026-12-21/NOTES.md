# Hardening of 2026-12-21: commit gate, date-of-birth and address redaction

Two items from the open list, closed with unit tests that were each shown to fail when the behaviour is broken on purpose.
(The `schema.sql` item has its own folder: `eval/schema-lock-2026-12-21/`.) All tests ran with the Maven inside the pulled
`maven:3.10.2-eclipse-temurin-27` image (JDK 27), which avoided the wrapper's Maven 3.10.3 download.

## 1. A turn is never stored for a request that was answered 503

**The race (recorded in `eval/db-timeouts-2026-12-21/NOTES.md`):** `ChatService.chat` checked "was I cancelled?" and then saved
the turn. If the 45 s deadline fired between the check and the save, the caller got a 503 but the turn was still stored, so a
retry found the question already in the history.

**The fix:** `chat/CommitGate`, one atomic switch per request. The worker takes it just before saving
(`CommitGate.beginCommit()` in `ChatService`); the deadline tries to take it when time is up (`RequestDeadline`).
Exactly one side wins: if the deadline wins, the request saves nothing and the caller gets the 503; if the worker wins, the
deadline waits up to 10 s (`DEFAULT_COMMIT_GRACE_MILLIS`: the database's own statement limit is 5 s and the save is a few
statements) and the caller gets the reply of the turn that was stored. The streaming endpoint behaves the same: no error event for
a turn that was stored.

**Tests (14 new):** `CommitGateTest` (6, including 5,000 rounds of both sides arriving together: never both, never neither),
`RequestDeadlineCommitTest` (6, including 600 racing calls with a 3 ms deadline: stored turns == answered requests, with a
mix of answered and refused calls), `ChatServiceCommitGateTest` (2, the wiring line in `ChatService`).
Broken on purpose, each caught: the deadline cancelling a request that is already saving (5 failures, 1 error); the deadline not
waiting for a saving request (2 failures, 1 error); the `beginCommit()` line removed from `ChatService` (2 failures).

**Not covered:** a save that is stuck past the 10 s grace (a database that ignores its own 5 s statement timeout). The deadline
then gives up (`WARN` in the log) and the turn may still be stored. Also not covered: work before the save point
(`setContext`, conversation claiming) can still happen for a request that is later refused; it stores no turn.
Not run live: the unit tests prove the logic, but no live run forced the deadline to land inside a real save.

## 2. Dates of birth and street addresses are redacted

`PiiRedactor` already covered SSNs, cards, e-mails, phone numbers and policy/claim ids. Added:

- **Date of birth**, only when a birth word leads into the date ("born on", "DOB:", "date of birth is", "birthday", "birthdate"),
  in the usual numeric and written forms. A date without a birth word is left alone, so "the effective date is 01/01/2025" is safe.
- **US-style street addresses** (number, street name, street word such as Street/Ave/Rd/Lane/Blvd, optional unit and
  ", City, ST 12345") and **PO boxes**. The words between the number and the street word must not be everyday words
  ("30 days after the Court order" is not an address).

**Tests (`PiiRedactorDobAddressTest`, 37):** 9 DOB forms and 9 address forms are redacted; the rest of the sentence survives
("I live at 12 Oak St, Austin, TX 78701. Do I need flood coverage?" becomes "I live at [ADDRESS]. Do I need flood coverage?");
14 ordinary insurance sentences are unchanged; **every line of the three question sets and the nine documents** is unchanged by
the new patterns (more than 300 lines, no false positive); pathological long inputs finish well inside 5 s. Emptying the
everyday-word list made 4 ordinary-text cases fail (a first, weaker attempt that left most of the list in place was not caught and
is not counted).

**Not covered, said plainly:** people's names (needs an NER model: a new dependency or download, not done; a test records that
names are still stored), addresses outside the US street format, a date of birth with no birth word before it ("03/04/1985 is
when I was born"), and any recall measurement on real data. These are patterns checked on synthetic cases, not a measured recall.

## 4. Found by review after the PR was open, and fixed

The automatic Sourcery review of PR #15 flagged two recall gaps in the new redaction. I checked both against the compiled class
before changing anything, and both were real:

- `my birthday is on March 4, 1985` and `my date of birth was on 03/04/1985` were **not redacted**: the pattern accepted one
  linking word ("is" / "was" / "on") between the birth word and the date, not two. Now up to three (is, was, on, falls, the), so
  "birthday falls on ...", "date of birth is the 4th of March ..." are covered too.
- `12 Oak Street Apt #12, Austin, TX 78701` left `Apt #12, Austin, TX 78701` in the stored text: the unit pattern did not allow
  `#` after "Apt", so the optional unit and the city/state/ZIP after it were skipped. Now `Apt #12`, `Unit #4`, `Suite 100`,
  `Apt 4B` and `Unit B` are all part of the address, and `unit price` / `aptitude` after a street are left alone.

Tests added: 4 date forms and 7 unit forms (301 in total). **Mutation check:** with the previous two patterns put back, 8 of the 48
tests in `PiiRedactorDobAddressTest` fail; with the fix all pass, and the corpus check (no line of the three question sets or
the nine documents is changed) still passes.

Other Sourcery findings, **not** fixed here (my reading, not tested):
- *Older stored turns are not re-redacted when a conversation is continued, so a date of birth stored before this change can still
  reach the model.* True by construction; applies only to rows written before the change, and this database holds synthetic test
  data. Re-redacting restored history is a reasonable follow-up.
- *Two overlapping requests for the same conversation can overwrite each other's turn in the Postgres session store.* Plausible and
  **not caused by this PR** (the store has always done load, append, upsert); `CommitGate` was never meant to serialise
  conversations. Not reproduced or measured.
- The review lists 11 findings in all; I read the ones the bot summarised in its inline comments, not every one.

## 3. Redeployed to the k3d cluster and re-checked

`scripts/deploy-k3d.sh` (tests skipped there; they had been run in the build image) put all three changes on the cluster.

- Both pods started in about 1.6 s on the new build against the **populated** database, running the new `schema.sql` through
  Spring's own script runner: no errors, 0 restarts. Row counts were not taken before the redeploy, so "no data lost" rests on
  there being nothing to change (no DDL ran), not on a before/after count.
- `eval/hardening-2026-12-20/verify_cluster.py`, unchanged (`verify_cluster_after_redeploy.txt`): **23 of 24**. The golden eval
  inside the cluster is still 89/106 with 0 unexpected failures (so the redaction change did not move any answer), a pod killed
  mid-conversation lost no request, and the gateway limit still works.
- **The one failure is C11 again**, for the same reason as on 2026-12-21's earlier run (`eval/fresh-cluster-2026-12-21/`): it
  expects at least 186 stored messages from the old database and the cluster held 94. Its index check passed (`indexes=4`).
  Not edited to hide it.

## Totals

Full suite: 301 tests, 0 failures (before these changes: 235). The first version of this branch had 290; the 11 added after review are
described in section 4. The cluster redeploy in section 3 ran the 290-test version of the code; the 11-test fix below was
tested but not redeployed.
