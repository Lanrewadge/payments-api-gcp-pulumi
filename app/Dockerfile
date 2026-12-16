FROM eclipse-temurin:25-jdk-alpine AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -B -ntp -q dependency:go-offline
COPY src src
# Tests run in CI with Testcontainers before this image is built
RUN ./mvnw -B -ntp -q package -DskipTests \
 && java -Djarmode=tools -jar target/ledger-api-*.jar extract --destination /out

FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /out/ ./
USER app
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["java", "-jar", "ledger-api-0.0.1-SNAPSHOT.jar"]
