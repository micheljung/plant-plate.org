# Stop with `docker stop -t 60` (worst case 10 s Netty + 40 s worker join); see docs/RUNBOOK.md.
FROM gradle:9.5.1-jdk21 AS build
WORKDIR /src
COPY . .
RUN gradle installDist --no-daemon

FROM eclipse-temurin:21-jre
RUN useradd -r -u 10001 app && mkdir /data && chown app /data
COPY --from=build /src/build/install/vegan-gastro /app
ENV DB_PATH=/data/vegan-gastro.db
VOLUME /data
EXPOSE 8080
USER app
# No curl/wget assumed in the JRE image: a tiny Java client from the app jar does the check.
HEALTHCHECK --interval=30s --timeout=10s --start-period=20s --retries=3 \
  CMD ["java", "-cp", "/app/lib/*", "com.vegangastro.tools.HealthCheckKt"]
ENTRYPOINT ["/app/bin/vegan-gastro"]
