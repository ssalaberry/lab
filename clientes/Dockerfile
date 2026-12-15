FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY clientes/pom.xml clientes/pom.xml
COPY direcciones/pom.xml direcciones/pom.xml
COPY clientes/src clientes/src
RUN mvn -pl clientes -am package -DskipTests

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /src/clientes/target/*.jar app.jar
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "app.jar"]
