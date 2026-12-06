# =============================================================================
# Admission Shorts Studio — Spring Boot 4 / Java 21 / FFmpeg 운영 Dockerfile
# 충남도립대학교 상시 가동 서버 PC 및 클라우드 컨테이너 공통 이미지
# =============================================================================

# Stage 1: Gradle 빌드
FROM eclipse-temurin:21-jdk AS builder
WORKDIR /workspace

COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
RUN chmod +x gradlew && ./gradlew dependencies --no-daemon

COPY src ./src
RUN ./gradlew bootJar --no-daemon -x test

# Stage 2: 경량 런타임 (JRE 21 + FFmpeg + 한글 자막/워터마크 폰트 Noto CJK)
FROM eclipse-temurin:21-jre
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg fonts-noto-cjk curl tzdata \
    && ln -snf /usr/share/zoneinfo/Asia/Seoul /etc/localtime \
    && echo "Asia/Seoul" > /etc/timezone \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system appuser && useradd --system --gid appuser appuser \
    && mkdir -p /app/uploads && chown -R appuser:appuser /app

COPY --from=builder /workspace/build/libs/*.jar /app/app.jar
RUN chown appuser:appuser /app/app.jar

USER appuser

ENV PORT=8080 \
    TZ=Asia/Seoul \
    APP_STORAGE_LOCAL_DIR=/app/uploads \
    APP_FFMPEG_BINARY=ffmpeg \
    APP_FFMPEG_FONT_PATH=/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
  CMD curl -fsS http://localhost:8080/api/v1/health || exit 1

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-Djava.security.egd=file:/dev/./urandom", "-jar", "/app/app.jar"]
