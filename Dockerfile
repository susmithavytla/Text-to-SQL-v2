FROM eclipse-temurin:17-jdk-jammy AS build
WORKDIR /project
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw
COPY config/ config/
COPY samples/ samples/
COPY src/ src/
COPY docs/golden.json docs/golden.json
RUN ./mvnw -B -ntp package

FROM eclipse-temurin:17-jre-jammy AS runtime
WORKDIR /app
COPY --from=build /project/target/platform.jar ./platform.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/platform.jar"]
