# ---- build: compile and package (tests run in CI / scripts/deploy-k3d.sh before this)
FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /build
# Maven files kept from an earlier CI build (for a first or a local build .m2-seed/ holds only .keep), so Maven fetches what is missing
# instead of everything. The repository is /m2, not the default /root/.m2, so CI can copy it back out of this stage (ci.yml).
COPY .m2-seed/ /m2/
COPY pom.xml .
# Maven Central answers 429 (rate limit) to busy CI runners now and then; that failed the required "Container image" check on
# main once (2026-12-21) although nothing was wrong. Try up to 4 times, waiting longer each time, before giving up.
# own layer: re-downloaded only when pom.xml changes
RUN for i in 1 2 3 4; do \
      mvn -B -ntp -q -Dmaven.repo.local=/m2 dependency:go-offline && exit 0; \
      echo "dependency download failed (attempt $i of 4), retrying"; sleep $((i * 20)); \
    done; exit 1
COPY src ./src
RUN for i in 1 2 3 4; do \
      mvn -B -ntp -q -Dmaven.repo.local=/m2 -DskipTests package && cp target/insurance-rag-chatbot-*.jar app.jar && exit 0; \
      echo "build failed (attempt $i of 4), retrying"; sleep $((i * 20)); \
    done; exit 1

# ---- run: glibc JRE on purpose (ONNX Runtime has no musl/Alpine build), non-root
FROM eclipse-temurin:25-jre
# Security fixes for the base image's OS packages (glibc, openssl, shadow ...) that the vulnerability scan reports: the base image
# is rebuilt less often than the distribution publishes them. The version of each package is whatever is current at build time.
RUN apt-get -o Acquire::Retries=3 update \
 && apt-get -o Acquire::Retries=3 -y upgrade \
 && rm -rf /var/lib/apt/lists/*
# /usr/bin/pebble (a service manager the base image ships, built with Go 1.27.3) is not owned by any package, nothing here starts it
# (the ENTRYPOINT is java) and the image scan reports four fixable High Go standard-library findings in it. Carrying an unused
# binary only to have to patch it is worse than not carrying it.
RUN rm -f /usr/bin/pebble
RUN useradd --system --uid 10001 --home-dir /app --shell /usr/sbin/nologin app
WORKDIR /app
COPY --from=build /build/app.jar app.jar
COPY data ./data
COPY eval ./eval
COPY models ./models
USER 10001
ENV SERVER_ADDRESS=0.0.0.0 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 --enable-native-access=ALL-UNNAMED"
EXPOSE 8765
ENTRYPOINT ["java", "-jar", "app.jar"]
