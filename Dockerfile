# syntax=docker/dockerfile:1
# Multi-arch: docker buildx build --platform linux/amd64,linux/arm64 -t release-watch .

FROM gradle:8.14.3-jdk21 AS builder
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
# Fetch dependencies in their own layer so code changes don't download them again.
RUN gradle --no-daemon -q dependencies > /dev/null
COPY src ./src
RUN gradle --no-daemon -q installDist -x test && mv build/install/release-watch /app

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --home-dir /data --shell /usr/sbin/nologin rw \
    && mkdir -p /data /config /keys \
    && chown rw /data
COPY --from=builder /app /opt/release-watch
USER 10001
# Inside the container the server must listen on all interfaces; publish the port on the host's
# loopback only: docker run -p 127.0.0.1:8686:8686 ...
ENV RELEASE_WATCH_HOST=0.0.0.0 \
    RELEASE_WATCH_CONFIG=/config/config.yaml \
    JAVA_OPTS="-XX:MaxRAMPercentage=75"
VOLUME /data
EXPOSE 8686
ENTRYPOINT ["/opt/release-watch/bin/release-watch"]
CMD ["serve"]
