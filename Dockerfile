# Build stage: only :common and :server are included (see .dockerignore and settings.gradle).
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY . .
RUN chmod +x gradlew && ./gradlew :server:fatJar --no-daemon

FROM eclipse-temurin:25-jre
WORKDIR /app
RUN useradd --system --uid 10001 --create-home --shell /usr/sbin/nologin mapserver \
    && mkdir -p /data \
    && chown mapserver:mapserver /data
COPY --from=build /src/server/build/libs/multiplayer-map-server-*-all.jar /app/server.jar
USER mapserver
ENV MPMAP_DATA_DIR=/data
VOLUME ["/data"]
EXPOSE 8787
ENTRYPOINT ["java", "-jar", "/app/server.jar"]
