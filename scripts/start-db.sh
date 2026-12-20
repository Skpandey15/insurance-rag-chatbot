#!/usr/bin/env bash
# Starts (or restarts) the local Postgres + pgvector container used by the app.
# Dev-only credentials (rag/rag); the port is bound to localhost only.
set -euo pipefail
NAME=rag-pg
if docker ps -a --format '{{.Names}}' | grep -qx "$NAME"; then
  docker start "$NAME" >/dev/null
  echo "Started existing container $NAME"
else
  docker run -d --name "$NAME" \
    -e POSTGRES_USER=rag -e POSTGRES_PASSWORD=rag -e POSTGRES_DB=ragchat \
    -p 127.0.0.1:5433:5432 -v rag-pgdata:/var/lib/postgresql/data \
    pgvector/pgvector:pg17 >/dev/null
  echo "Created container $NAME (pgvector/pgvector:pg17) on 127.0.0.1:5433"
fi
