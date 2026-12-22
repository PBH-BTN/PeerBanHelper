FROM --platform=$BUILDPLATFORM node:26-alpine AS build_web
ARG GIT_HASH
COPY webui /webui
WORKDIR /webui
RUN npm i -g pnpm && CI=1 pnpm i
RUN pnpm run build

FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk-alpine AS build
RUN apk add git
COPY . /build
WORKDIR /build
COPY --from=build_web webui/dist src/main/resources/static
RUN chmod +x ./gradlew && ./gradlew clean build --no-daemon

FROM docker.io/bellsoft/liberica-runtime-container:jdk-all-25-musl AS jre_build
ARG JLINK_MODULES=java.base,java.desktop,java.sql,java.naming,jdk.unsupported,jdk.management,jdk.management.agent,java.instrument,jdk.attach,jdk.jfr,jdk.jcmd,jdk.naming.dns,jdk.localedata,jdk.charsets,jdk.zipfs
RUN jlink \
    --add-modules "${JLINK_MODULES}" \
    --strip-debug \
    --no-header-files \
    --no-man-pages \
    --compress=zip-6 \
    --output /opt/jre

FROM docker.io/bellsoft/alpaquita-linux-base:stream-musl
LABEL maintainer="https://github.com/PBH-BTN/PeerBanHelper"
USER 0
EXPOSE 9898
ENV TZ=UTC
WORKDIR /app
VOLUME /tmp
RUN apk add --no-cache tzdata
COPY --from=jre_build /opt/jre /opt/jre
COPY --from=build /build/build/libraries /app/libraries
COPY --from=build /build/build/libs/PeerBanHelper.jar /app/PeerBanHelper.jar
ENV PATH="/opt/jre/bin:${PATH}"
ENTRYPOINT ["sh", "-c", "java -XX:-UseBASE64Intrinsics -XX:+UseCompactObjectHeaders -XX:SoftMaxHeapSize=386M --enable-native-access=ALL-UNNAMED --add-opens=java.desktop/java.awt=ALL-UNNAMED --add-opens=java.desktop/sun.awt.windows=ALL-UNNAMED --add-opens=java.desktop/sun.lwawt=ALL-UNNAMED --add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED --add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED -Djdk.attach.allowAttachSelf=true -Dsun.net.useExclusiveBind=false -Dpbh.release=docker -Djava.awt.headless=true -XX:+UseG1GC -XX:G1PeriodicGCInterval=60000 -XX:MaxHeapFreeRatio=15 -XX:MinHeapFreeRatio=5 -Xss512k -XX:+UseStringDeduplication -XX:-ShrinkHeapInSteps -XX:MaxRAMPercentage=85.0 -jar PeerBanHelper.jar"]
