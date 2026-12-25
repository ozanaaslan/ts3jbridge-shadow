# First build the server (see README.md), then in the folder above: docker build -t shadow-server -f docker/Dockerfile .
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY server/target/server/ ./
RUN useradd --system --uid 10001 shadowserver && mkdir /data && chown shadowserver /data
USER shadowserver
ENV SHADOW_DATA=/data JAVA_TOOL_OPTIONS=-Xmx256m
VOLUME /data
EXPOSE 9797/tcp 9797/udp
ENTRYPOINT ["java", "-jar", "shadow-server.jar"]
