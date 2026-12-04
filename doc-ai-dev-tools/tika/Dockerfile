# Tika server for the Doc AI dev tools: unmodified Apache Tika built from source at a pinned ref.
#   docker build -t doc-ai-tika --build-arg TIKA_REF=4.3.0-rc1 .
# TIKA_REF is a tag or branch of apache/tika. The first build downloads Tika's Maven dependencies and takes a while.

FROM maven:3.9-eclipse-temurin-21 AS build
ARG TIKA_REF=4.3.0-rc1
RUN apt-get update && apt-get install -y --no-install-recommends git unzip && rm -rf /var/lib/apt/lists/*
RUN git clone --depth 1 --branch "${TIKA_REF}" https://github.com/apache/tika.git /src
WORKDIR /src
# "install", not "package": modules load Tika's annotation processor from the local Maven repository, and at a tag that
# is not released yet it is in no remote one.
RUN mvn -q -B install -Pfast -am -pl :tika-server-standard \
    && mkdir /opt/tika-dev \
    && unzip -q tika-server/tika-server-standard/target/tika-server-standard-*.zip -d /opt/tika-dev

# The released "full" image supplies the JRE, tesseract and fonts; the server built above replaces its Tika.
FROM apache/tika:4.1.0-full
COPY --from=build /opt/tika-dev /opt/tika-dev
COPY tika-config.json /config/tika-config.json
EXPOSE 9998
# The embedding API key is read at start from a file mounted at /run/secrets/jina_api_key, so it is not part of the
# image or of the container's configuration. Without the file the key is a placeholder (the config requires the variable
# to exist) and only the "dummy" engine works.
ENTRYPOINT ["sh", "-c", "if [ -r /run/secrets/jina_api_key ]; then export JINA_API_KEY=\"$(cat /run/secrets/jina_api_key)\"; else export JINA_API_KEY=not-set; fi; exec java -cp '/opt/tika-dev/*:/opt/tika-dev/lib/*' org.apache.tika.server.core.TikaServerCli -h 0.0.0.0 -c /config/tika-config.json"]
