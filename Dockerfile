# syntax=docker/dockerfile:1

# (a) Web build: runs on the builder's platform, output is static files.
FROM --platform=$BUILDPLATFORM node:22-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
RUN npm run build

# (b) Java build.
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY . .
# The cache mount keeps the Gradle distribution and dependencies between builds.
RUN --mount=type=cache,id=firstcert-gradle,target=/root/.gradle,sharing=locked \
    ./gradlew :app:installDist --no-daemon

# (c) Runtime.
FROM eclipse-temurin:25-jre
RUN groupadd --system firstcert && useradd --system --gid firstcert --no-create-home firstcert
COPY --from=build /src/app/build/install/firstcert /opt/firstcert
COPY --from=web /web/dist /opt/firstcert/web
USER firstcert
ENTRYPOINT ["/opt/firstcert/bin/firstcert"]
