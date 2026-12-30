FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package -DskipTests
# With the libraries next to the jar, and not packed inside it, the service can start its reader processes from the same files.
RUN java -Djarmode=tools -jar target/processor.jar extract --destination /app

# Not the Alpine variant: the Go services compress Kafka messages with Snappy, and Java's Snappy library needs glibc.
FROM eclipse-temurin:21-jre
RUN useradd --system --no-create-home app
USER app
COPY --from=build /app /app
EXPOSE 8080
# Java would use only a quarter of the memory. More than this would leave too little for the four reader processes.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=40", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/processor.jar"]
