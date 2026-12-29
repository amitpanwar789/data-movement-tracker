FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package -DskipTests

# Not the Alpine variant: the Go services compress Kafka messages with Snappy, and Java's Snappy library needs glibc.
FROM eclipse-temurin:21-jre
RUN useradd --system --no-create-home app
USER app
COPY --from=build /src/target/processor.jar /app/processor.jar
EXPOSE 8080
# Java would use only a quarter of the memory. Four very large files at once need about 1 GB of it.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/processor.jar"]
