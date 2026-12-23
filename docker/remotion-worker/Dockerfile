FROM node:22-bookworm-slim

WORKDIR /app

# Chromium & font dependencies required by @remotion/renderer
RUN apt-get update && apt-get install -y --no-install-recommends \
    chromium \
    ffmpeg \
    fontconfig \
    libnss3 \
    libatk-bridge2.0-0 \
    libdrm2 \
    libxkbcommon0 \
    libgbm1 \
    libasound2 \
    libxshmfence1 \
    curl \
    && rm -rf /var/lib/apt/lists/*

ENV REMOTION_CHROME_EXECUTABLE=/usr/bin/chromium
ENV PUPPETEER_SKIP_CHROMIUM_DOWNLOAD=true

COPY package.json tsconfig.json ./
RUN npm install --no-audit --no-fund

COPY public ./public
COPY src ./src
COPY server.mjs ./server.mjs

EXPOSE 8103
CMD ["node", "server.mjs"]
