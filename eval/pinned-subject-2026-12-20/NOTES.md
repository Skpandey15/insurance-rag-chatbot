# Pinned conversation subject, 2026-12-20

Problem: after more than 6 pointer follow-ups ("What is its deductible range?") in one conversation, the original question has
left the 12-turn history window and a pointer borrows the previous pointer, so the topic is lost (cluster check C8a: 6 of 57).

Fix: `Session.subject` (the latest question that stands on its own, redacted), stored in the new column `sessions.subject`
(`ALTER TABLE ... ADD COLUMN IF NOT EXISTS`, nullable); `FollowUpQuery` falls back to it when the window has no stand-alone
question. An injection attempt never becomes the subject.

| File | What it shows |
|---|---|
| `verify_pinned_subject.py` | 11 live checks against a scratch database, with the pre-change jar as the control. |
| `verify_pinned_subject_run1_control_criterion_too_strict.txt` | First run: 10/11. The only failure was my control check, which demanded that the last 3 pointers all fail. Pointer 14 resolved by chance (its borrowed text, the previous pointer, overlaps the collision sections). The new jar passed every check in this run. |
| `verify_pinned_subject_run2.txt` | Final run with the control criterion relaxed to "the first 6 resolve and at least half of the later ones fail": 11/11. **I changed that criterion after seeing run 1**, which is why run 1 is kept. Control: `YYYYYYnnnYnnnY` (8 of 14; after the window 2 of 8). New jar: 14 of 14. |

Also checked: the old table is upgraded in place; the subject survives a restart; a new stand-alone topic replaces it; the SSN
typed into a question is not in the database; an old pod serving a turn of a conversation written by a new pod does not erase
the subject (so a rolling update is safe); a conversation stored before the upgrade keeps working but is not repaired.

Unit tests: 12 new (FollowUpQueryTest 7, ChatServiceHelpersTest 1, SessionTest 4). With the fallback removed, 3 of them fail.
