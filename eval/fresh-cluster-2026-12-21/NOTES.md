# Fresh k3d cluster and redeploy, 2026-12-21

Why: the local cluster still ran the build from before the database-timeout work (#13) and the three Dependabot
image bumps (#1, #3, #7). The owner asked for a clean Docker and Kubernetes setup and a fresh deploy on the
latest versions, and chose the widest of three offered scopes ("wipe everything").

## What was done

1. Deleted all 4 k3d clusters, all 23 containers, all 59 volumes (39 GB) and all 111 images (42 GB) on the local
   Colima Docker. The real EKS context and a separate stopped Colima profile were not touched.
2. Created one new cluster on the newest stable k3s (k3d 5.9.0 was already the newest k3d):

   ```
   k3d cluster create platform --image rancher/k3s:v1.37.4-k3s1 -p "18081:80@loadbalancer"
   ```

3. Deployed `main` at a3c12d7 (local unit tests skipped, because CI had just passed on that commit; skipping also
   avoided downloading the new Maven wrapper distribution):

   ```
   KUBE_CONTEXT=k3d-platform SKIP_TESTS=1 ./scripts/deploy-k3d.sh      # console output: deploy_console.txt
   ```

   Base images were pulled fresh: build `maven:3.10.2-eclipse-temurin-27`, runtime `eclipse-temurin:25-jre`.

## What is running

| Part | Version |
|---|---|
| Kubernetes (k3s) | v1.37.4+k3s1, containerd 2.3.8 |
| App JVM in the pods | OpenJDK 25.0.5 (LTS) |
| PostgreSQL | 17.12, pgvector extension 1.0.0 |
| Pods | 2 x rag-chatbot + postgres-0, all Ready, 0 restarts; kube-system pods 0 restarts |

## Result of `eval/hardening-2026-12-20/verify_cluster.py` (unchanged script, `verify_cluster_fresh.txt`)

23 of 24 checks passed, including the golden eval inside the cluster image (89/106, 0 unexpected failures), a pod
deleted mid-conversation (6 of 6 requests answered, replacement ready after 13 s), and the gateway burst test
(10 answered, then 70 refused with 429).

**The one failure is C11**, and it is the check's assumption, not the app: it requires at least 186 stored messages
(the old populated database) and the new database held 36. The index half of C11 passed (`indexes=4`). The script was
not edited to hide this.

## Not run

- The database-timeout live script (`eval/db-timeouts-2026-12-21/verify_timeouts.py`) was run against a scratch
  database in a local Postgres container (jar run on the host, before the Dependabot image bumps), not against this
  cluster. The timeouts are in this cluster's build, but their live behaviour here was not re-measured.
- No load test. The old clusters that saturated the VM are gone, so a valid one may now be possible, but the VM's
  idle load has not been measured.
- Search mode only: no Claude credentials are in the cluster on purpose, and caller authentication is off.
- JDK 21 locally (the pom targets 21; CI uses 21; the image builds on 27 and runs on 25).

## State left behind

The cluster database holds 36 test messages written by the verification run. A list of what was deleted was kept
outside the repository because it names unrelated local projects and a cloud registry address.

`deploy_console.txt` is the deploy script output with terminal colour codes removed; nothing else was changed.
