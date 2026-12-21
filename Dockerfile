# ---- build: compile and package (tests run in CI / scripts/deploy-k3d.sh before this)
FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -ntp -q dependency:go-offline          # own layer: re-downloaded only when pom.xml changes
COPY src ./src
RUN mvn -B -ntp -q -DskipTests package \
 && cp target/insurance-rag-chatbot-*.jar app.jar

# ---- run: glibc JRE on purpose (ONNX Runtime has no musl/Alpine build), non-root
FROM eclipse-temurin:25-jre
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
