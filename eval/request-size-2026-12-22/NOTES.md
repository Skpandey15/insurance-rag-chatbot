# Nothing limited the size of a request body (fixed 2026-12-22)

## What was wrong

A question is cut to 1,000 characters and a feedback comment to 500, but only after the whole JSON body had been read and parsed into memory. Neither
the application nor Tomcat limited a JSON body (Tomcat's `maxPostSize` covers form posts only).

`verify_request_size_live.py`, on the jar from `main` with the pod's heap (`-Xmx921m`):

- one 40 MB question was accepted and answered (HTTP 200);
- **sixteen 40 MB feedback bodies at once gave seven HTTP 500s and 14 `OutOfMemoryError` lines in the log**, with resident memory up from 889 to
  1,390 MB. The process survived and answered the next question, but in the pod (1,536 Mi limit) that is close enough to be killed.

`/v1/feedback` is the easy target: the admission limit does not cover it, and the per-client rate limit does not stop a few callers sending at once.

## What changed

`RequestSizeLimitFilter` refuses a body over `app.limits.max-request-bytes` (default **65,536**) with **413** and a message the chat page shows as it
is. A declared `Content-Length` is judged on the header without reading anything; a chunked body is read at most one byte past the limit and, if it
fits, replayed to the application. It is a servlet filter on every path, placed just after the request-metrics filter so refusals are counted
(`http_server_requests_seconds_count{status="413"}`). 0 switches it off; a negative number fails the start.

**One behaviour change:** a question between 64 KiB and the old "anything" is now refused instead of silently cut to 1,000 characters. Anything under
64 KiB behaves as before.

## Checked

- Live, after: all four single 40 MB cases (question and comment, declared and chunked) get 413; sixteen at once get sixteen 413s, no
  `OutOfMemoryError`, the next question is answered; a 60,000-character question, ordinary questions (declared and chunked) and a chunked streaming
  request work. 12/12 (`verify_request_size_live.txt`).
- Tests: 11 on the filter and its settings and 3 through a real embedded Tomcat. Suite 499 tests, 0 failures, 1 skipped.
- 17 deliberate breakages of the filter, its registration and its setting: all caught.

## Not covered

- A single 40 MB refusal took about 1 s (the client is still sending when the answer goes out); I did not look into the pause.
- Slow senders: a chunked request that trickles in still holds a virtual thread until Tomcat's read timeout, as before.
- Header and URL sizes are left at Tomcat's defaults. The gateway (Traefik) has no body limit of its own.
- The cluster runs the older image until the next redeploy.
