#!/usr/bin/env bash
# Compile and run one study lab against this project's classpath (it already contains the Anthropic SDK).
#   study/run.sh week1/Week1OfflineLoop        (no credentials needed)
#   study/run.sh week1/Week1ManualToolLoop     (needs credentials, makes real, billed API calls)
set -euo pipefail
cd "$(dirname "$0")/.."
lab="${1:?usage: study/run.sh week1/<ClassName>}"
class="$(basename "$lab")"
mkdir -p study/.build
[ -f study/.build/cp.txt ] || ./mvnw -q dependency:build-classpath -Dmdep.outputFile=study/.build/cp.txt >/dev/null
CP="$(cat study/.build/cp.txt)"
javac --release 21 -Xlint:-options -cp "$CP" -d study/.build/classes study/week*/*.java
exec java -cp "study/.build/classes:$CP" "$class"
