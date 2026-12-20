# Load test, 2026-12-20

`loadtest.py` starts the jar natively (heap 921 MB, the pod's setting) against a scratch database `loadtest` in the `rag-pg`
container, with search mode (`app.llm.provider=extractive`), and runs a closed loop at increasing worker counts. It records
per level: requests per second, p50/p95/p99 of the 200 answers, error mix, JVM CPU cores and peak resident memory, Little's law
(workers = throughput x mean latency, about 1.00 when the harness is honest), and the environment: Mac load average, the
Docker VM's busy cores before and during the level, and the app's database round trip before it.

## What each file is

| File | What it shows |
|---|---|
| `smoke_calm_run1.json`, `smoke_calm_run2.json` | Two short runs (5 to 6 s per level) taken while the VM was calm. 100 to 144 answers/s at 2 to 4 workers, p95 under 70 ms, no errors, no full GC. CPU per answer 76 to 85 ms. |
| `loadtest_run1_aborted_vm_saturated.txt` | First full run, stopped. **It also contains my own mistake**: I killed the application JVM during the N=8 level (a `cut` in my process check hid the port flag, so the first check missed and the second killed it), which is why that level shows 127,257 connection errors. N=1 to 4 in it are real and show the VM stalls (N=2: 0.4 requests/s). Kept because it is how I found the VM problem. |
| `loadtest_run2_aborted_vm_stalls.txt` | Second full run with the environment sampling added, stopped after N=4: four requests took 39 s each while the VM sat at 5.4 busy cores and the database round trip read 486 ms. |
| `loadtest.py` | The tool. Needs the `rag-pg` container, the built jar, `models/`, port 18765. |

## What the environment was

The Docker VM has 4 CPUs and runs `rag-pg`, `k3d-platform` and three other k3d clusters (paygate, cicd-reference, kafka-lab with
three nodes). Their control planes each idle at about 35% CPU (`docker stats`, one sample). The VM's busy cores read 4.4 to 5.5
every time I sampled them over about an hour, so every level in the full runs is flagged `NOISY START`. I did not look at what
the VM was doing before that hour. The Mac itself was not the limit (15 cores, load average 7 to 9).

## What I would and would not claim

* **Would:** about 75 to 110 ms of JVM CPU per search-mode answer; the heap is not the constraint at this load; with a slow
  database the service hangs rather than fails, because only connection acquisition has a timeout.
* **Would not:** any requests-per-second figure for the cluster, any p95 at a given load, or anything about overload behaviour
  past 4 workers. No valid run reached it.
* The warm-up level and the calm smoke runs are short and run on a laptop, not in the pod.

To produce the real curve: stop the other k3d clusters (they are yours, I did not touch them), then
`python3 -I eval/load-test-2026-12-20/loadtest.py`. The script waits up to 20 s per level for a calm moment and marks the level
`NOISY START` otherwise, so a clean run is visible as such.
