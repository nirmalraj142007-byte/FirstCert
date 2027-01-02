# syntax=docker/dockerfile:1

# (a) Web build: runs on the builder's platform, output is static files.
FROM --platform=$BUILDPLATFORM node:22-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
RUN npm run build

# (b) Java build: also on the builder's platform, since bytecode is the same for every one.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY . .
# The cache mount keeps the Gradle distribution and dependencies between builds.
RUN --mount=type=cache,id=firstcert-gradle,target=/root/.gradle,sharing=locked \
    ./gradlew :app:installDist --no-daemon

# (c) Runtime, for the target platform. Its RUN commands are emulated on another one.
FROM eclipse-temurin:25-jre
# The app calls the port of phishing_catcher, so the whole image is under its licence; docs/licences.md.
LABEL org.opencontainers.image.source=https://github.com/nirmalraj142007-byte/FirstCert \
      org.opencontainers.image.licenses=GPL-3.0-only
# curl is for the health check. The package lists stay in a temporary mount, out of the image.
# The index directory is the one place the user writes to.
RUN --mount=type=tmpfs,target=/var/lib/apt/lists \
    apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && groupadd --system firstcert \
    && useradd --system --gid firstcert --no-create-home firstcert \
    && mkdir -p /opt/firstcert/index \
    && chown firstcert:firstcert /opt/firstcert/index
# The CLI's default paths (data/, ct/src/test/resources/tiles) are relative to this directory.
WORKDIR /opt/firstcert
COPY --from=build /src/app/build/install/firstcert ./
COPY --from=web /web/dist ./web
# What replay --source fixtures and api read: the log list, watchlists, scorer configuration,
# Tranco list and saved tiles.
COPY data/ct/log_list.json data/ct/
COPY data/watchlist/ data/watchlist/
COPY config/ config/
COPY data/tranco/ data/tranco/
COPY ct/src/test/resources/tiles/ ct/src/test/resources/tiles/
# The lists of the detectors that FirstCert is compared with.
COPY baselines/top500/top500-v1.txt baselines/top500/
COPY baselines/dnstwist/ baselines/dnstwist/
COPY LICENSE licences/Apache-2.0.txt
COPY baselines/phishing-catcher/LICENSE licences/GPL-3.0.txt
COPY docs/licences.md licences/README.md
# What /api/results and /charts serve; .dockerignore keeps the raw results out.
COPY results/ results/
ARG GIT_SHA=""
ENV FC_WEB_DIR=/opt/firstcert/web \
    FC_RESULTS_DIR=/opt/firstcert/results \
    FC_INDEX_DIR=/opt/firstcert/index \
    FC_GIT_SHA=$GIT_SHA
USER firstcert
EXPOSE 8080
# For the api command. The index is built before the server listens, hence the start period.
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --start-interval=1s --retries=3 \
    CMD curl -fsS "http://localhost:${FC_HTTP_PORT:-8080}/healthz" || exit 1
ENTRYPOINT ["/opt/firstcert/bin/firstcert"]
