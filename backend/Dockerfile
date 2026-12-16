# Stage 1: Build
FROM maven:3.9.5-eclipse-temurin-17 AS builder
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn clean package -DskipTests

# Stage 2: Run
FROM eclipse-temurin:17-jre
WORKDIR /app
RUN mkdir -p /app/drivers
COPY --from=builder /app/target/wmdb-backend-*.jar app.jar
ENV TZ=Asia/Shanghai
EXPOSE 8088
ENTRYPOINT ["java", "-Dloader.path=/app/drivers", "-jar", "app.jar"]
