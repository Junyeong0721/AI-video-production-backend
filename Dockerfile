# =============================================================================
# Admission Shorts Studio — Spring Boot 4 / Java 21 / FFmpeg 운영 Dockerfile
# 충남도립대학교 상시 가동 서버 PC 및 클라우드 컨테이너 공통 이미지
# =============================================================================

# Stage 1: Gradle 빌드
FROM eclipse-temurin:21-jdk-jammy AS builder
WORKDIR /workspace

COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
RUN chmod +x gradlew && ./gradlew dependencies --no-daemon

COPY src ./src
RUN ./gradlew bootJar --no-daemon -x test

# Stage 2: 경량 런타임 (JRE 21 + FFmpeg + 한글 시네마/TVCF 번들 폰트)
FROM eclipse-temurin:21-jre-jammy
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg fonts-noto-cjk fontconfig curl tzdata \
    && ln -snf /usr/share/zoneinfo/Asia/Seoul /etc/localtime \
    && echo "Asia/Seoul" > /etc/timezone \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 1000 appuser && useradd --uid 1000 --gid 1000 --create-home appuser \
    && mkdir -p /app/uploads /app/fonts && chown -R appuser:appuser /app/uploads /app/fonts

# 번들 한글 시네마·TVCF 폰트(Pretendard, GowunBatang, BlackHanSans) 시스템 등록
COPY src/main/resources/fonts/ /app/fonts/
RUN cp /app/fonts/* /usr/local/share/fonts/ && fc-cache -fv

# 실행 JAR은 root 읽기전용(0444)으로 배치해 런타임 권한으로 변조 불가
COPY --from=builder /workspace/build/libs/*.jar /app/app.jar
RUN chmod 0444 /app/app.jar

USER appuser

ENV PORT=8080 \
    TZ=Asia/Seoul \
    APP_STORAGE_LOCAL_DIR=/app/uploads \
    APP_FFMPEG_BINARY=ffmpeg \
    APP_FFMPEG_FONT_DIR=/app/fonts \
    APP_FFMPEG_FONT_PATH=/app/fonts/Pretendard-SemiBold.otf

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
  CMD curl -fsS http://localhost:8080/api/v1/health || exit 1

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50.0", "-Djava.security.egd=file:/dev/./urandom", "-jar", "/app/app.jar"]
