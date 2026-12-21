# Redacting people's names (added 2026-12-21, OFF by default)

Until now the redactor caught SSNs, cards, e-mails, phone numbers, policy ids, dates of birth and street addresses by pattern, and **not names**,
so a customer who typed "my name is ..." had the name stored in the conversation log. This adds a small neural model that finds names and
replaces them with `[NAME]`, after the patterns have run, in the chat question and in the feedback comment (the two places `PiiRedactor` is used).

**The switch is OFF** (`app.redaction.names.enabled=false`) and is off in the cluster: the model is a 109 MB download and every redacted text costs
CPU and memory (numbers below), and none of this has been measured on real customer text.

## What was downloaded (approved by the owner on 2026-12-21)

From `https://huggingface.co/Xenova/bert-base-NER/resolve/main/` (licence on the model page: MIT; an ONNX export of `dslim/bert-base-NER`; the
metadata I fetched does not say what data the base model was trained on, and that is worth a question to the insurer's legal people before real use):

| File | Bytes | Check |
|---|---|---|
| `onnx/model_quantized.onnx` (int8) | 108,952,255 | SHA-256 `caaee70a...49648` equals the value Hugging Face publishes for the file (its LFS object id) |
| `tokenizer.json` | 668,923 | the file's git blob id equals Hugging Face's; SHA-256 computed here and pinned in the script |
| `config.json` | 999 | same |

`scripts/fetch-ner-model.sh` downloads the three files into `models/xenova-bert-base-ner/` (git-ignored) and verifies all three checksums; tried on the
real files (passes) and on a copy with one byte changed (fails, exit 1). No new jar: the tokenizer (DJL) and ONNX Runtime were already on the classpath.
CI does **not** fetch this model, so the tests that need it skip themselves there.

## How it works

1. The pattern rules run first. The name model then sees the already-redacted text.
2. The text is cut into windows of at most 500 characters at whitespace; only the first 5,000 characters are examined (a chat question is capped at
   1,000 anyway, a feedback comment at 5,000 before redaction). A longer text is counted in `rag_redaction_names_unexamined_total`; the patterns
   still cover all of it.
3. The model labels each token (person / organisation / place / misc / other). Only person labels are used. A word split into pieces is judged by its
   first piece and keeps all its pieces. Consecutive name words become one `[NAME]`.
4. The model is **cased**, so text typed ALL in lower case or ALL in capitals is first rewritten with a capital at the start of each word (same length,
   so offsets stay valid). This was added after the first measurement (below).
5. Failures: if the model fails on a window the names in it are not redacted, `rag_redaction_names_failures_total` is incremented and one warning per
   10 seconds is logged; the request still works, with the patterns applied. If the switch is on and the model cannot be loaded the **start fails**
   with a message naming the script (an operator who asked for name redaction must not run without it unnoticed).
6. Overlapping spans are merged; spans outside the text are ignored.

Meters (Prometheus, via `/v1/admin/metrics`, present only when the switch is on): `rag_redaction_names_time_seconds` (timer), `..._found_total`,
`..._failures_total`, `..._unexamined_total`.

## How well it works (invented names only)

`NameRedactionEvalTest` (`-Dner.eval=true`, full output in `report.txt`). 30 question templates written for this test, names made up from lists of
first names and surnames of several origins, 300 samples per row, fixed seed. **These sentences are tidier than real customer text, and no real data
was used, so read the numbers as an upper bound.**

| Name written as | Whole name removed | Without the case rewrite |
|---|---|---|
| "John Smith" in a normal sentence | 299/300 (99.7 %) | same |
| whole message in lower case | 299/300 (99.7 %) | **21/300 (7.0 %)** |
| whole message in capitals | 298/300 (99.3 %) | **29/300 (9.7 %)** |
| uncommon names ("Thandiwe Ndlovu") | 294/300 (98.0 %) | same |
| "Smith, John" | 287/300 (95.7 %) | same |
| "John" alone | 299/300 (99.7 %) | same |
| "J. Smith", "Mr. Smith" | 100 % | same |

- The first run showed the model almost blind to lower case and capitals (7 % and 10 %): people do type "my name is john smith". The case rewrite
  fixed that in the invented set. It costs nothing extra (one pass, not two).
- What it leaves: `Please send the claim status to Ifeoma Featherstonehaugh by email.` (an uncommon pair, found by no label), and the second word of
  "Last, First" in about 4 % of cases.
- **Wrongly replaced:** 0 of the 106 golden questions, in normal case, lower case and capitals. Of 30 hand-written questions with no person but
  places, companies, cars and terms: 2 (`Hurricane Ian` and `Uber driving`, both become `[NAME]`); with the case rewrite, lower case 1/30 and capitals
  1/30 (`hurricane ian`). A false positive here only costs a little context in the stored text and in the retrieval query.
- The golden eval gives the same result with the switch on and off: 89/106, 0 unexpected failures (live run below).

## What it costs

Same machine as the other measurements here (15 CPUs visible, Java 27, ONNX Runtime with 1 thread per text):

| | Time | CPU |
|---|---|---|
| a typical golden question (about 70 characters) | 7.0 ms median, 10.3 p95 | 7.1 ms |
| 1,000 characters (the question cap) | 108 ms | 109 ms |
| 5,000 characters (a feedback comment at the cap) | 538 ms | 539 ms |
| 1 / 4 / 8 / 16 callers at once | 140 / 523 / 904 / 1,500 questions per second | 7.2 / 7.7 / 8.8 / 9.9 ms each |

Cost grows with the text (about 0.4 ms per token), so a flood of 1,000-character questions costs about 110 ms of one core each; the per-caller rate
limit (30 a minute) and the admission limit bound that, but I did not load-test it with the switch on. With 2 or 4 ONNX threads a question is faster
(4.0 / 2.6 ms) and costs more CPU (8.1 / 10.4 ms), so 1 thread is the default.

On the real jar (live check below), `POST /v1/chat/sync` over the 106 golden questions one after the other: median 18.2 -> 25.2 ms (**+7.0 ms**),
p95 22.0 -> 31.4 ms (+9.5). Resident memory of the java process after the run: +35 MB in the final run and +144 MB in the first (it moves with
heap growth, so treat it as "tens to a hundred-odd MB, not measured properly"). The pod limit is 1,536 Mi; the model file alone is 109 MB.
**The cluster's image would also need the model**: `Dockerfile` copies `models/`, so an image built after `scripts/fetch-ner-model.sh` contains it
(+110 MB); the CI image does not, because CI does not fetch it.

## Live check on the real jar

`verify_ner_live.py` (output `verify_ner_live.txt`): the jar from this branch, a scratch database `ner_live` in the local k3d cluster's Postgres (created
and dropped by the script; the cluster's own database is not touched), search mode. **24/24 checks pass:** with the switch off the database holds the
names as typed, the e-mail and phone number redacted, and no name meters exist; with it on both names in a question, a lower-case name and a name in a
feedback comment are `[NAME]`, the meters count exactly the 4 names sent with 0 failures, the golden eval is 89/106 with 0 unexpected failures in both
runs; with the switch on and no model folder the app exits with code 1 and the log names `fetch-ner-model.sh`.
The first run (`..._run1_script_expectations.txt`) failed on my script, not the app: I expected 5 names where the script sends 4, and one check
stored a string where a boolean was needed.

## Tests and how they were checked

68 new tests: span logic (18), case rewrite and windows (14), how `PiiRedactor` applies a tagger (15: overlap, bad spans, a tagger that throws or
returns `null`), the switch (7: the shipped `application.yml` has it off, no model = start fails, a folder that is not a model fails), and 14 that
run the real model (skipped when it is not downloaded, so **not run by CI**). The whole suite: 459 tests, 0 failures, 1 skipped (the evaluation).

36 deliberate breakages of the new code, one at a time: 33 were caught first time. The 3 survivors showed real gaps in the tests: a span with a
negative start was only caught by luck (an exception that is swallowed), a special token was ignored only because of an initial value, and a name
that is one split word was never tested alone. Tests were added and all 36 are now caught. One bug was found by a test, not a breakage: a tagger
that returned `null` crashed the request outside the guard; fixed, and overlapping spans are now merged instead of one being dropped (dropping left
part of a name behind).

## Not covered / known weaknesses

- **No real customer text.** Names are invented, sentences are tidy. Typos, nicknames, names that are ordinary words ("Hope", "Mark"), non-English
  text, several names in a list, names inside e-mail signatures: not measured.
- Some people's names will be missed and some words will be wrongly replaced; this lowers the chance a name is stored, it does not remove it. It is not
  a compliance control by itself.
- The model failing at run time lets that window's names through (counted, warned, not failed). Whether to fail the request instead is a policy choice.
- Older stored turns are not re-redacted (no migration); answers are not redacted.
- The switch is off in the cluster and nothing was redeployed. Memory (pod limit 1,536 Mi) and CPU under load with the switch on are not measured;
  no CPU limit is set on the pod, so the name step competes with answering.
- The model tests are not part of the required checks; adding the 109 MB file to CI (with a cache, like the relevance model) is a CI step left for later.
