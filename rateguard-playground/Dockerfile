# Runtime image for the optional playground.
# Build the jar first (from the repository root):  mvn -DskipTests package
FROM eclipse-temurin:25-jre

RUN groupadd --system rateguard && useradd --system --gid rateguard --no-create-home rateguard
WORKDIR /app
COPY target/rateguard-playground-*.jar /app/app.jar
USER rateguard

EXPOSE 8090
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
