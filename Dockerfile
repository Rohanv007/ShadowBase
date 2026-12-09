FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /workspace
COPY pom.xml .
COPY src ./src
RUN mvn clean package -DskipTests

FROM eclipse-temurin:17-jre-alpine

WORKDIR /app
COPY --from=build /workspace/target/shadowbase-1.0-SNAPSHOT.jar /app/shadowbase.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/shadowbase.jar", "--server"]
