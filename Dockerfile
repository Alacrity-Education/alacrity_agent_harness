# Build stage: compile with the Maven wrapper (it downloads Maven itself).
FROM eclipse-temurin:27-jdk AS build
WORKDIR /src
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN ./mvnw -q -B dependency:go-offline
COPY src/ src/
RUN ./mvnw -q -B -DskipTests package && cp target/aah-*.jar /app.jar

# Runtime stage: JRE only, non-root user.
FROM eclipse-temurin:27-jre
RUN groupadd --system aah && useradd --system --gid aah --no-create-home aah
COPY --from=build /app.jar /app/app.jar
USER aah
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
