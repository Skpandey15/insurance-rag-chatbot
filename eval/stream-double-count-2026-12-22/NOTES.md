# A streamed question was checked twice (fixed 2026-12-22)

## What was wrong

A streamed answer goes through the servlet container twice: when the request arrives, and again (an ASYNC dispatch) when the stream has finished. Spring
runs the interceptors both times. The admission limit already allowed for that; the per-client rate limit and the caller check did not.

`verify_stream_count_live.py`, on the jar from `main`, burst of 3:

- **only 2 streamed questions were answered instead of 3**: each cost two requests;
- the second response arrived with its `final` event but **was cut off without the end marker of the stream**, and the server logged 3 `ERROR` lines
  (`getOutputStream() has already been called`): the second pass tried to write its 429 into the finished stream.

`/v1/chat` is what the chat page uses, so this affected every page user who is not exempt (in the cluster everyone comes through the gateway): with a
pod's default burst of 10, five questions in quick succession used up the whole allowance. How the page shows a cut-off stream was not checked in a
browser. The same second pass in the
caller check would append a 401 to the stream if a sign-in token expired while the answer was streaming (shown by a unit test with a moved clock; too
narrow a window to reproduce live).

## What changed

`RateLimitInterceptor` and `AuthInterceptor` skip the ASYNC dispatch. A client cannot request one: only the container makes it, after the request has
already passed both checks. Every other kind of dispatch is checked as before.

## Checked

- Live, after: three questions answered completely, the fourth a clean 429, no `ERROR` line. 5/5 (`verify_stream_count_live.txt`).
- Tests (4 new): through the real `CustomerAccess` registration, a burst of 3 gives 3 streamed answers and nothing is written after the stream; only the
  ASYNC dispatch is free; a token that expired mid-stream appends nothing while every other dispatch is still refused. They failed before the fix.
  Suite: 489 tests, 0 failures, 1 skipped. Five deliberate breakages of the fix, all caught.

## Not covered

The cluster runs the older image until the next redeploy. The gateway's own limit (Traefik) was never affected: it counts arriving requests.
