FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /code
COPY pom.xml .
COPY src src
RUN mvn -B -DskipTests package
FROM eclipse-temurin:21-jre
COPY --from=build /code/target/payments-1.0.0.jar /app.jar
USER 10001
ENTRYPOINT ["java","-jar","/app.jar"]
