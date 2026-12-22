# syntax=docker/dockerfile:1
# Multi-arch: docker buildx build --platform linux/amd64,linux/arm64 -t release-watch .

# The build output is JVM bytecode, so the builder always runs on the build machine's own platform.
FROM --platform=$BUILDPLATFORM gradle:8.14.3-jdk21 AS builder
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
# Fetch dependencies in their own layer so code changes don't download them again.
RUN gradle --no-daemon -q dependencies > /dev/null
COPY src ./src
RUN gradle --no-daemon -q installDist -x test && mv build/install/release-watch /app

FROM eclipse-temurin:21-jre
LABEL org.opencontainers.image.title="release-watch" \
      org.opencontainers.image.description="Self-hosted MCP server that monitors App Store Connect and Google Play releases and Crashlytics crash rates" \
      org.opencontainers.image.source="https://github.com/diasjakupov/release-watch" \
      org.opencontainers.image.licenses="MIT" \
      io.modelcontextprotocol.server.name="io.github.diasjakupov/release-watch"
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
