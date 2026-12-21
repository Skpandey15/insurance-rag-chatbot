# Redaction cost grew with the square of the text (found and fixed 2026-12-21)

## What was wrong

`PiiRedactor` is a chain of regular expressions. Two of them made the engine do quadratic work on long input:

| Pattern | Hostile text | 10,000 chars | 20,000 | 40,000 |
|---|---|---|---|---|
| e-mail (`[A-Za-z0-9._%+-]+@...`) | any long run of letters, digits, dots or dashes (also a long run of digits, "policy " + a long token, "a@b" + letters) | 0.3 s | 1.3 s | 5.3 s |
| birth date (`\s*[:=(-]?\s*` after "born") | "born" + spaces | 2.0 s | 8.0 s | 32.7 s |

The e-mail pattern tried every start position inside a long run, ran to the end of the run each time, found no "@" and gave up: n starts times n
characters. The birth-date separator was two `\s*` with an optional character between them, so a run of spaces could be split between the two in n
different ways, each tried in turn.

Why it mattered: nothing limits the size of a request body, and `FeedbackController` redacted the whole comment BEFORE cutting it to 500
characters. One feedback comment of a few hundred kilobytes would have kept one CPU busy for hours; a handful in parallel would have starved the
service (chat answers need the same CPUs). Found because the unit test `PiiRedactorDobAddressTest.longOrAwkwardInputDoesNotTakeLong` timed out
on the CI runner of PR #22 (5 s limit; 1.6 s locally). The test was right and my first reading, "slow runner", was wrong: the cost was real and the
test inputs happened to sit just under the limit on a fast laptop.

Not every pattern was at fault. 26 hostile shapes at three sizes (`verify_...` is the feedback endpoint; the shapes are listed in
`PiiRedactorCostTest`) found exactly these two patterns; the street-address, phone, card, SSN, policy-id and PO-box patterns are linear.

## What changed

1. E-mail: the local part is `{1,64}+` (RFC 5321's maximum, possessive) instead of `+`. A lookbehind ("a match can only begin where the run
   begins") also removes the cost but skips an address glued to the end of the previous match (`a@b.cc-d@e.ff`); a differential test against the
   old pattern found that, so the bound was used instead. A local part longer than 64 characters is not a valid address; its last 64 are still
   redacted and the characters before them stay in the text (36 of them in a 100-character case). That is a (small) change in what is redacted and
   it is tested (`aLocalPartLongerThanSixtyFourCharactersIsStillRedactedFromItsLast64`).
2. Birth date: separator written `\s*(?:[:=(-]\s*)?`, which matches exactly the same text but cannot split a run of spaces two ways.
3. `FeedbackController.storableComment`: the comment is cut at 5,000 characters (ten times the stored limit) BEFORE redaction, so the work is
   bounded whatever a pattern does in future. It cannot let anything through: the stored 500 characters always come from well before the cut (an
   address of about 30 characters becomes "[ADDRESS]", so even 5,000 characters of addresses leave over 1,000 after redaction;
   `aCommentThatShrinksTheMostWhenRedactedStillFillsTheKeptTextFromBeforeTheCut`).

## How it was checked

* `PiiRedactorCostTest`: 25 hostile shapes at 160,000 characters, each under 2 s (fixed code needs under 0.1 s; the old code needed over a minute,
  so the bound has a wide margin on a slow CI machine in both directions). Two differential tests compare the new patterns with copies of the old
  ones on 40,000 random inputs each (addresses with damage around them; birth dates built from birth words, separators and date formats), and require
  that thousands of those inputs really contained a match, so a comparison of two empty results cannot pass.
* 8 of 8 deliberate breakages caught (old e-mail pattern, lookbehind variant, local-part bound 8, TLD of 3 letters, old birth-date separator, one
  linking word instead of three, comment not cut before redaction, cut at 400).
* `verify_feedback_cost_live.py`, on real jars (main at 5f78098 against this change), through the real HTTP endpoint: before the fix "born" + 40,000
  spaces took 44.2 s and 40,000 letters 5.6 s; after, 1,000,000 characters of either took 0.01 s or less (all answered 400 "unknown messageId", i.e.
  nothing stored; the comment is redacted before the database says so, which is exactly the work an attacker would cause).
  Output: `verify_feedback_cost_live.txt`.

## What this does not cover

* Request bodies are still unlimited in size at the HTTP layer; the 1,000,000-character comment above was read and parsed in full before being cut.
  A body-size limit (Tomcat `max-http-form-post-size` does not apply to JSON; it needs a filter or the ingress) is a separate item.
* Chat questions are cut to `maxQuestionChars` before redaction already; the chat path was not the exposed one. Older stored turns are not re-redacted.
* Patterns other than the 26 shapes tried might still be slow. The cost test is a net, not a proof; a fuzzing run against the redactor was not done.
