# Stage 1: Cache Gradle dependencies
FROM gradle:jdk25 AS cache
RUN mkdir -p /home/gradle/cache_home
ENV GRADLE_USER_HOME=/home/gradle/cache_home
COPY build.gradle.* gradle.properties /home/gradle/app/
COPY gradle /home/gradle/app/gradle
WORKDIR /home/gradle/app
RUN gradle dependencies --no-daemon

# Stage 2: Build Application
FROM gradle:jdk25 AS build
COPY --from=cache /home/gradle/cache_home /home/gradle/.gradle
COPY --chown=gradle:gradle . /home/gradle/src
WORKDIR /home/gradle/src
# Build the fat JAR using shadowJar for better native library support
RUN gradle :server:shadowJar --no-daemon

# Stage 3: FFmpeg-Builder
FROM debian:bullseye-slim AS ffmpeg-builder

ENV FFMPEG_VERSION 8.1.2

RUN apt-get update && \
    apt-get install -y --no-install-recommends build-essential pkg-config wget tar zlib1g-dev ca-certificates nasm && \
    rm -rf /var/lib/apt/lists/*

WORKDIR /src
RUN wget https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz && \
    tar xf ffmpeg-${FFMPEG_VERSION}.tar.xz

WORKDIR /src/ffmpeg-${FFMPEG_VERSION}

RUN ./configure \
    --enable-shared \
    --disable-static \
    --enable-pic \
    --enable-avutil \
    --enable-avcodec \
    --enable-avformat \
    --enable-avdevice \
    --enable-swscale \
    --enable-swresample \
    --disable-doc \
    --disable-ffplay \
    --extra-libs="-ldl -lm -lz -lrt"

RUN make -j$(nproc) && make install

# Stage 4: fpcalc-Builder (yum has no chromaprint package)
FROM debian:bullseye-slim AS fpcalc-builder

ENV CHROMAPRINT_VERSION 1.5.1

RUN apt-get update && \
    apt-get install -y --no-install-recommends wget ca-certificates && \
    rm -rf /var/lib/apt/lists/*

WORKDIR /src
RUN wget https://github.com/acoustid/chromaprint/releases/download/v${CHROMAPRINT_VERSION}/chromaprint-fpcalc-${CHROMAPRINT_VERSION}-linux-x86_64.tar.gz && \
    tar xf chromaprint-fpcalc-${CHROMAPRINT_VERSION}-linux-x86_64.tar.gz

# Stage 5: Create the Runtime Image
FROM amazoncorretto:25 AS runtime

ARG APP_USER_ID=1000
ARG APP_GROUP_ID=1000

RUN yum update -y && yum install -y python3.13 python3.13-pip libstdc++ zlib glibc shadow-utils fontconfig dejavu-sans-fonts && \
    yum clean all && rm -rf /var/cache/yum

RUN ln -sf /usr/bin/python3.13 /usr/bin/python3
# gamdl is pinned because its major versions changed the CLI.
# Check regularly whether upstream has released a new version.
# Last checked: 2026-12-20
# tiddl from ssupt/tiddl feat/single-auth-capability-sessions: hot patch so downloads reach max quality.
# Check regularly whether upstream tiddl has merged or fixed this, then switch back to the PyPI package.
# Last checked: 2026-09-24
RUN python3 -m pip install --break-system-packages --no-cache-dir tidal-dl-ng syncedlyrics "gamdl[widevine]==5.0" https://github.com/ssupt/tiddl/archive/refs/heads/feat/single-auth-capability-sessions.zip

COPY --from=ffmpeg-builder /usr/local/lib/libav*.so* /usr/lib/
COPY --from=ffmpeg-builder /usr/local/lib/libsw*.so* /usr/lib/

COPY --from=ffmpeg-builder /usr/local/bin/ffmpeg /usr/bin/
COPY --from=ffmpeg-builder /usr/local/bin/ffprobe /usr/bin/

COPY --from=fpcalc-builder /src/chromaprint-fpcalc-1.5.1-linux-x86_64/fpcalc /usr/local/bin/fpcalc

ENV LD_LIBRARY_PATH="/usr/lib:/usr/local/lib"

RUN groupadd -g $APP_GROUP_ID appgroup && useradd -u $APP_USER_ID -g appgroup -s /bin/bash -m -d /home/appuser appuser

EXPOSE 8080

RUN mkdir /app
RUN chown appuser:appgroup /app

RUN mkdir /data
RUN chown appuser:appgroup /data

RUN mkdir -p /home/appuser/.tiddl /home/appuser/.gamdl
RUN mkdir -p /home/appuser/.config/tidal_dl_ng
RUN chown -R appuser:appgroup /home/appuser

COPY --chown=appuser:appuser docker/tiddl/config.toml /home/appuser/.tiddl/config.toml
COPY --chown=appuser:appuser docker/tdn-config/settings.json /home/appuser/.config/tidal_dl_ng/settings.json
COPY --from=build --chown=appuser:appgroup /home/gradle/src/server/build/libs/*.jar /app/synara-api.jar
COPY --from=build --chown=appuser:appgroup /home/gradle/src/data/cover-assets /app/cover-assets

USER appuser

ENV AUDIO_TRACKS_PATH="/data/Tidal/Tracks"
ENV AUDIO_ALBUMS_PATH="/data/Tidal/Albums"
ENV AUDIO_PLAYLISTS_PATH="/data/Tidal/Playlists"
ENV AUDIO_TRANSCODE_PATH="/data/Tidal/Transcode"
ENV AUDIO_CUSTOM_PATH="/data/Synara/custom"
ENV PODCASTS_LIBRARY_PATH="/data/Synara/podcasts/library"
ENV PODCASTS_IMPORTS_PATH="/data/Synara/podcasts/imports"
ENV DATA_IMAGES_PATH="/data/Tidal/Images"
ENV DATA_QUIZZES_PATH="/data/Synara/Quizzes"
ENV DATA_COVER_ASSETS_PATH="/app/cover-assets"
ENV ACOUSTID_API_KEY="Y2A24vXli6"

ENV AUDIO_TRACKS_SECONDARY_PATH="/data/Synara"

ENV HOME=/home/appuser
ENTRYPOINT ["java","--enable-native-access=ALL-UNNAMED","-jar","/app/synara-api.jar"]