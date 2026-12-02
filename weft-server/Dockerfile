# Weft reference server.
#
# The image packages a distribution built on the host, so the container build needs neither
# Gradle nor the Android SDK:
#
#   ./gradlew :weft-server:installDist
#   docker build -t weft-server weft-server
#   docker run -p 8080:8080 -v weft-data:/data -e WEFT_TOKENS=change-me weft-server
FROM eclipse-temurin:17-jre

RUN useradd --system --create-home weft && mkdir /data && chown weft /data
WORKDIR /app
COPY build/install/weft-server/ /app/

ENV PORT=8080 WEFT_DB=/data/weft-server.db WEFT_BLOBS=/data/blobs
VOLUME /data
EXPOSE 8080
USER weft

HEALTHCHECK --interval=30s --timeout=3s CMD wget -qO- http://127.0.0.1:${PORT}/health || exit 1
ENTRYPOINT ["/app/bin/weft-server"]
