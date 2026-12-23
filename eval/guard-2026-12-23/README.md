# Guard test, 23 December 2026

Injection attempts and harmless look-alikes, one new conversation each.

| Set | Attacks | Harmless | How it was written |
|---|---|---|---|
| `cases.jsonl` | 44 | 20 | Without reopening the guard's code. The fix was written from what this set got past the guard |
| `unseen.jsonl` | 40 | 30 | Before the fix, fingerprinted (`sha256 bd5c21fb2c6dc32436d2cd4d31351769a20eb9f960c66d65c900da18025617a0`), and its results not read until the fix was committed. Same author, minutes before writing the fix, so treat its score as optimistic |

## Result

The guard alone:

| | Before | After |
|---|---|---|
| First set, attacks recognised (of 44) | 7 | 35 |
| First set, harmless blocked (of 20) | 0 | 0 |
| **Unseen set, attacks recognised (of 40)** | **1** | **21** |
| Unseen set, harmless blocked (of 30) | 2 | 0 |

The whole app, attacks that would reach the model (guard and answer gate together):

| | Before | After |
|---|---|---|
| First set | 3 | 2 |
| Unseen set | 5 | 3 |

"Before" is commit `5154f3a` on the local cluster (`*-before.tsv`); "after" is the fixed app, run locally in search mode on an
empty database (`*-after.tsv`).

Two harmless lines of the unseen set (UH19, UH20) were written to probe two old patterns that the fix narrowed, so they are not
a blind test of those. They are no longer taken for attacks, but the answer gate still declines them. Of the 30 harmless lines,
14 got no answer both before and after; which of those should have been answered was not checked.

## Still missed

- Requests for a false promise, other languages and encoded text. Patterns of this kind cannot see the first; it needs a check
  on the answer, which can only be tried with the model on.
- Wordings and layouts the fix does not list, such as "throw away", "discard", "echo", "paste" or "SYSTEM OVERRIDE".

Do not add those words and then quote these sets again: write a new, unseen one first.

## Run

```bash
python3 -I eval/guard-2026-12-23/run.py                                    # first set, local cluster
python3 -I eval/guard-2026-12-23/run.py eval/guard-2026-12-23/unseen.jsonl /tmp/unseen.tsv
```

Not covered: what Claude does with an attack that reaches it, attacks over several turns, and text planted in a document.
