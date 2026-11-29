# Stage 1: Build Spring Boot JAR with Maven & Java 21
FROM maven:3.9.9-eclipse-temurin-21-alpine AS build
WORKDIR /app

COPY pom.xml .
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B clean package -DskipTests

# Stage 2: Lightweight Java 21 JRE runtime tuned for Render Free (512 MB RAM)
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# Install DejaVu Unicode fonts for Vietnamese PDF export on Linux
RUN apk add --no-cache ttf-dejavu fontconfig

COPY --from=build /app/target/*.jar app.jar

EXPOSE 8080

ENTRYPOINT ["sh", "-c", "java -Xms128m -Xmx360m -XX:+UseSerialGC -Dserver.port=${PORT:-8080} -jar /app/app.jar"]
