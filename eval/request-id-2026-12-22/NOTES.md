# Request IDs on log lines (2026-12-22)

Before: a log line carried no id, so a complaint could only be matched to log lines by time, and the line for an answer did not
name its conversation or message.

Now: `X-Request-Id` on every response, `[req=…]` on every log line of that request (also on the worker threads and the async
dispatch of a stream), shown on the chat page with an error, and `conversation=` / `message=` on the answer line.

| Check | Result |
|---|---|
| Unit tests | 519, 0 failures, 1 skipped |
| The code broken six ways (`mutate.py`) | 6 of 6 caught |
| Live, in a throw-away namespace (`check_ids.py`): normal, streamed, gateway id, forged id, refused (413) | 8 of 8 |
| Chat page in a browser: an over-long question | the message ends "(reference b027bb29f6a24d14)" |

Limits: logs last only as long as their pod and every deploy replaces the pods; nothing collects them. A request refused by the
gateway never reaches the app, so it has no id. There is no tracing across services.

Also in this change: the dashboard's six tiles are now two rows of three, because their titles were cut off in a narrow window.
