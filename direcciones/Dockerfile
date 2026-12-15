FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY clientes/pom.xml clientes/pom.xml
COPY direcciones/pom.xml direcciones/pom.xml
COPY direcciones/src direcciones/src
RUN mvn -pl direcciones -am package -DskipTests

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /src/direcciones/target/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
