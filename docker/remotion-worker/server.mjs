import crypto from "node:crypto";
import express from "express";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { bundle } from "@remotion/bundler";
import { openBrowser, renderMedia, selectComposition } from "@remotion/renderer";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.PORT || 8103);
const CACHE_DIR = process.env.REMOTION_CACHE_DIR || path.join(os.tmpdir(), "cnsu-remotion-cache");
const MAX_CACHE_FILES = Number(process.env.REMOTION_CACHE_MAX_FILES || 36);
// v6.0.1: 기본 투명 알파 코덱을 초경량·고속 VP8(yuva420p, 3~6MB)로 전환 + 오버레이 720p 캡처(FFmpeg Lanczos 1080p 합성)로 Cold 3배+ 가속
const ALPHA_CODEC = (process.env.REMOTION_ALPHA_CODEC || "vp8").toLowerCase();
const OVERLAY_MAX_LONG_SIDE = Number(process.env.REMOTION_OVERLAY_MAX_LONG_SIDE || 1280);
const RENDER_CONCURRENCY = Math.max(
  2,
  Math.min(8, Number(process.env.REMOTION_CONCURRENCY) || Math.max(2, os.cpus().length - 1))
);
const MAX_CONCURRENT_RENDERS = Math.max(1, Math.min(4, Number(process.env.REMOTION_MAX_CONCURRENT_RENDERS || 2)));
const INTERNAL_WORKER_TOKEN = (process.env.INTERNAL_WORKER_TOKEN || "").trim();
const HEX_COLOR_RE = /^#[0-9a-fA-F]{6}$/;

let activeRenders = 0;
const renderWaiters = [];

async function acquireRenderSlot() {
  if (activeRenders < MAX_CONCURRENT_RENDERS) {
    activeRenders++;
    return;
  }
  await new Promise((resolve) => renderWaiters.push(resolve));
  activeRenders++;
}

function releaseRenderSlot() {
  activeRenders = Math.max(0, activeRenders - 1);
  const next = renderWaiters.shift();
  if (next) next();
}

function safeHexColor(val, fallback) {
  const s = typeof val === "string" ? val.trim() : "";
  return HEX_COLOR_RE.test(s) ? s : fallback;
}

function safeStr(val, maxLen, fallback = "") {
  const s = typeof val === "string" ? val.trim() : "";
  return s ? s.slice(0, maxLen) : fallback;
}

const app = express();
app.use(express.json({ limit: "2mb" }));

// v6.2: INTERNAL_WORKER_TOKEN 설정 시 POST 렌더 엔드포인트에 상수시간 토큰 인증 강제 (/health는 헬스체크 허용)
app.use((req, res, next) => {
  if (!INTERNAL_WORKER_TOKEN || req.method === "GET" && req.path === "/health") {
    return next();
  }
  const provided = String(req.header("X-Internal-Worker-Token") || "");
  const a = Buffer.from(provided, "utf8");
  const b = Buffer.from(INTERNAL_WORKER_TOKEN, "utf8");
  if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
    return res.status(401).json({ error: "unauthorized" });
  }
  return next();
});

let cachedBundleUrl = null;
let bundlingPromise = null;
let warmBrowser = null;
let browserPromise = null;

async function ensureBundle() {
  if (cachedBundleUrl) return cachedBundleUrl;
  if (!bundlingPromise) {
    const entryPoint = path.join(__dirname, "src", "index.ts");
    bundlingPromise = bundle({
      entryPoint,
      publicDir: path.join(__dirname, "public"),
      webpackOverride: (cfg) => cfg,
    }).then((url) => {
      cachedBundleUrl = url;
      return url;
    });
  }
  return bundlingPromise;
}

/**
 * 상시 웜 Chromium 브라우저 인스턴스를 유지해 매 렌더링마다 발생하는 2회 콜드 부팅을 제거합니다 (v6.0).
 * 연결 단절·크래시 시 안전하게 새 인스턴스를 재생성합니다.
 */
async function ensureBrowser(forceRecreate = false) {
  if (!forceRecreate && warmBrowser) {
    try {
      // headless browser handle이 살아있는지 경량 확인
      if (typeof warmBrowser.isConnected !== "function" || warmBrowser.isConnected()) {
        return warmBrowser;
      }
    } catch {
      warmBrowser = null;
    }
  }
  if (forceRecreate && warmBrowser) {
    try {
      await warmBrowser.close({ silent: true });
    } catch {
      // ignore close error
    }
    warmBrowser = null;
  }
  if (!browserPromise) {
    const browserExecutable = process.env.REMOTION_CHROME_EXECUTABLE || undefined;
    browserPromise = openBrowser("chrome", {
      browserExecutable,
      chromiumOptions: {
        gl: "angle",
        disableWebSecurity: false,
      },
    })
      .then((browser) => {
        warmBrowser = browser;
        browserPromise = null;
        return browser;
      })
      .catch((err) => {
        browserPromise = null;
        throw err;
      });
  }
  return browserPromise;
}

function stableStringify(value) {
  if (value === null || typeof value !== "object") {
    return JSON.stringify(value);
  }
  if (Array.isArray(value)) {
    return "[" + value.map(stableStringify).join(",") + "]";
  }
  const keys = Object.keys(value).sort();
  return "{" + keys.map((k) => JSON.stringify(k) + ":" + stableStringify(value[k])).join(",") + "}";
}

function pickOverlayVisualProps(props) {
  const rawW = Math.max(320, Math.min(1920, Math.round(Number(props.width || 1280))));
  const rawH = Math.max(320, Math.min(1920, Math.round(Number(props.height || 720))));
  const longSide = Math.max(rawW, rawH);
  let renderW = rawW;
  let renderH = rawH;
  if (OVERLAY_MAX_LONG_SIDE > 0 && longSide > OVERLAY_MAX_LONG_SIDE) {
    const ratio = OVERLAY_MAX_LONG_SIDE / longSide;
    renderW = Math.max(320, Math.round((rawW * ratio) / 2) * 2);
    renderH = Math.max(320, Math.round((rawH * ratio) / 2) * 2);
  }
  const rawDur = Number(props.durationSec || 15);
  const safeDur = Number.isFinite(rawDur) ? Math.max(3, Math.min(60, Math.round(rawDur * 100) / 100)) : 15;
  const safeBeats = Array.isArray(props.beats)
    ? props.beats.slice(0, 8).map((b) => ({
        startSec: Number.isFinite(Number(b?.startSec)) ? Number(b.startSec) : 0,
        endSec: Number.isFinite(Number(b?.endSec)) ? Number(b.endSec) : 5,
        headline: safeStr(b?.headline, 40),
        subline: safeStr(b?.subline, 80),
        accentWord: safeStr(b?.accentWord, 32),
        placement: b?.placement === "behind" ? "behind" : b?.placement === "front_side" ? "front_side" : undefined,
      }))
    : [];
  return {
    template: safeStr(props.template, 32, "neon_pop"),
    layer: props.layer === "behind" ? "behind" : "front",
    width: renderW,
    height: renderH,
    fps: Math.max(15, Math.min(60, Math.round(Number(props.fps || 24)))),
    durationSec: safeDur,
    deptBadge: safeStr(props.deptBadge, 80),
    brandTitle: safeStr(props.brandTitle, 80),
    accentColor: safeHexColor(props.accentColor, ""),
    beats: safeBeats,
    cutPointsSec: Array.isArray(props.cutPointsSec)
      ? props.cutPointsSec.slice(0, 20).map((n) => Math.round(Number(n || 0) * 100) / 100)
      : [],
    audioEnvelope: Array.isArray(props.audioEnvelope)
      ? props.audioEnvelope.slice(0, 600).map((v) => Math.round(Number(v || 0) * 10) / 10)
      : [],
  };
}

function pickEndingCardProps(props) {
  const rawDur = Number(props.durationSec || 2.5);
  const safeDur = Number.isFinite(rawDur) ? Math.max(1, Math.min(10, Math.round(rawDur * 100) / 100)) : 2.5;
  return {
    width: Math.max(320, Math.min(1920, Math.round(Number(props.width || 1280)))),
    height: Math.max(320, Math.min(1920, Math.round(Number(props.height || 720)))),
    fps: Math.max(15, Math.min(60, Math.round(Number(props.fps || 24)))),
    durationSec: safeDur,
    badge: safeStr(props.badge, 120, "충남도립대학교"),
    headline: safeStr(props.headline, 120, "충남도립대학교"),
    subline: safeStr(props.subline, 160),
    cta: safeStr(props.cta, 120),
    accentColor: safeHexColor(props.accentColor, "#E8D28A"),
  };
}

function computeCacheKey(prefix, codecTag, props) {
  const hash = crypto
    .createHash("sha256")
    .update(prefix + "|" + codecTag + "|" + stableStringify(props))
    .digest("hex")
    .slice(0, 24);
  return `${prefix}-${codecTag}-${hash}`;
}

async function readCacheFile(cachePath) {
  try {
    const stat = await fs.stat(cachePath);
    if (stat.size > 512) {
      const now = new Date();
      await fs.utimes(cachePath, now, now).catch(() => {});
      return await fs.readFile(cachePath);
    }
  } catch {
    // cache miss
  }
  return null;
}

async function writeCacheFileAndPrune(cachePath, srcPath) {
  try {
    await fs.mkdir(CACHE_DIR, { recursive: true });
    const tmpDest = `${cachePath}.${process.pid}.${Date.now()}.tmp`;
    await fs.copyFile(srcPath, tmpDest);
    await fs.rename(tmpDest, cachePath);

    const entries = await fs.readdir(CACHE_DIR);
    const files = [];
    for (const name of entries) {
      if (name.endsWith(".tmp")) continue;
      const full = path.join(CACHE_DIR, name);
      try {
        const st = await fs.stat(full);
        if (st.isFile()) files.push({ full, mtimeMs: st.mtimeMs });
      } catch {
        // ignore
      }
    }
    if (files.length > MAX_CACHE_FILES) {
      files.sort((a, b) => a.mtimeMs - b.mtimeMs);
      const excess = files.slice(0, files.length - MAX_CACHE_FILES);
      await Promise.all(excess.map((f) => fs.rm(f.full, { force: true }).catch(() => {})));
    }
  } catch (err) {
    console.warn("[remotion-worker] cache write skipped:", err?.message || err);
  }
}

function resolveAlphaRenderProfile() {
  if (ALPHA_CODEC === "vp8") {
    return {
      codecTag: "vp8",
      ext: "webm",
      contentType: "video/webm",
      renderOpts: { codec: "vp8", pixelFormat: "yuva420p", imageFormat: "png" },
    };
  }
  if (ALPHA_CODEC === "vp9") {
    return {
      codecTag: "vp9",
      ext: "webm",
      contentType: "video/webm",
      renderOpts: { codec: "vp9", pixelFormat: "yuva420p", imageFormat: "png" },
    };
  }
  return {
    codecTag: "prores4444",
    ext: "mov",
    contentType: "video/quicktime",
    renderOpts: {
      codec: "prores",
      proResProfile: "4444",
      pixelFormat: "yuva444p10le",
      imageFormat: "png",
    },
  };
}

async function renderWithWarmBrowser(compositionId, props, renderOpts, outFile) {
  await acquireRenderSlot();
  try {
    const serveUrl = await ensureBundle();
    const browserExecutable = process.env.REMOTION_CHROME_EXECUTABLE || undefined;
    for (let attempt = 0; attempt < 2; attempt++) {
      let puppeteerInstance = undefined;
      try {
        puppeteerInstance = await ensureBrowser(attempt > 0);
      } catch (e) {
        console.warn("[remotion-worker] warm browser fallback to per-call launch:", e?.message || e);
        puppeteerInstance = undefined;
      }
      try {
        const composition = await selectComposition({
          serveUrl,
          id: compositionId,
          inputProps: props,
          browserExecutable,
          puppeteerInstance,
        });
        await renderMedia({
          composition,
          serveUrl,
          ...renderOpts,
          outputLocation: outFile,
          inputProps: props,
          browserExecutable,
          puppeteerInstance,
          concurrency: RENDER_CONCURRENCY,
        });
        return;
      } catch (err) {
        if (attempt === 0 && puppeteerInstance) {
          console.warn("[remotion-worker] warm browser render retry after error:", err?.message || err);
          continue;
        }
        throw err;
      }
    }
  } finally {
    releaseRenderSlot();
  }
}

app.get("/health", async (_req, res) => {
  let cacheEntries = 0;
  try {
    cacheEntries = (await fs.readdir(CACHE_DIR)).filter((f) => !f.endsWith(".tmp")).length;
  } catch {
    cacheEntries = 0;
  }
  const profile = resolveAlphaRenderProfile();
  res.json({
    status: "ok",
    service: "cnsu-remotion-tvcf-worker",
    version: "6.0.0",
    bundled: Boolean(cachedBundleUrl),
    browserWarm: Boolean(warmBrowser),
    alphaCodec: profile.codecTag,
    concurrency: RENDER_CONCURRENCY,
    cacheEntries,
    templates: ["neon_pop", "studio_frame", "relay_game", "cinema_trailer"],
  });
});

/**
 * 투명 알파 모션 오버레이 고속 렌더링 엔드포인트 (v6.0).
 * - 기본 ProRes 4444 (video/quicktime, yuva444p10le) 또는 VP8/VP9 (video/webm) + SHA-256 디스크 LRU 캐시 + 웜 Chromium 재사용
 */
app.post("/render-layer", async (req, res) => {
  const t0 = Date.now();
  const rawProps = req.body || {};
  const renderProps = pickOverlayVisualProps(rawProps);
  const profile = resolveAlphaRenderProfile();
  const layerName = renderProps.layer;
  const cacheKey = computeCacheKey(`layer-${layerName}`, profile.codecTag, renderProps);
  const cachePath = path.join(CACHE_DIR, `${cacheKey}.${profile.ext}`);

  const cached = await readCacheFile(cachePath);
  if (cached) {
    res.setHeader("Content-Type", profile.contentType);
    res.setHeader("Content-Length", String(cached.length));
    res.setHeader("X-Remotion-Cache", "HIT");
    res.setHeader("X-Remotion-Codec", profile.codecTag);
    console.log(`[remotion-worker] layer=${layerName} CACHE HIT (${(cached.length / 1024).toFixed(0)}KB, ${Date.now() - t0}ms)`);
    return res.status(200).send(cached);
  }

  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "cnsu-remotion-"));
  const outFile = path.join(tmpDir, `${layerName}.${profile.ext}`);
  try {
    await renderWithWarmBrowser("TvcfOverlay", renderProps, profile.renderOpts, outFile);
    await writeCacheFileAndPrune(cachePath, outFile);
    const bytes = await fs.readFile(outFile);
    res.setHeader("Content-Type", profile.contentType);
    res.setHeader("Content-Length", String(bytes.length));
    res.setHeader("X-Remotion-Cache", "MISS");
    res.setHeader("X-Remotion-Codec", profile.codecTag);
    console.log(
      `[remotion-worker] layer=${layerName} codec=${profile.codecTag} ${renderProps.width}x${renderProps.height} rendered (${(bytes.length / 1024).toFixed(0)}KB, ${Date.now() - t0}ms)`
    );
    res.status(200).send(bytes);
  } catch (err) {
    console.error("[remotion-worker] render-layer failed:", err);
    res.status(500).json({ error: "render-layer failed" });
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true }).catch(() => {});
  }
});

/**
 * 애니메이션 공식 엔딩카드(H.264 MP4) 고속 렌더링 엔드포인트 (v6.0.1).
 * - JPEG 캡처 + x264 veryfast + SHA-256 디스크 LRU 캐시 + 웜 Chromium 재사용
 */
app.post("/render-ending-card", async (req, res) => {
  const t0 = Date.now();
  const renderProps = pickEndingCardProps(req.body || {});
  const cacheKey = computeCacheKey("ending-card", "h264", renderProps);
  const cachePath = path.join(CACHE_DIR, `${cacheKey}.mp4`);

  const cached = await readCacheFile(cachePath);
  if (cached) {
    res.setHeader("Content-Type", "video/mp4");
    res.setHeader("Content-Length", String(cached.length));
    res.setHeader("X-Remotion-Cache", "HIT");
    console.log(`[remotion-worker] ending-card CACHE HIT (${(cached.length / 1024).toFixed(0)}KB, ${Date.now() - t0}ms)`);
    return res.status(200).send(cached);
  }

  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "cnsu-remotion-end-"));
  const outFile = path.join(tmpDir, "ending-card.mp4");
  try {
    await renderWithWarmBrowser(
      "EndingCard",
      renderProps,
      {
        codec: "h264",
        pixelFormat: "yuv420p",
        imageFormat: "jpeg",
        jpegQuality: 92,
        x264Preset: "veryfast",
        crf: 18,
      },
      outFile
    );
    await writeCacheFileAndPrune(cachePath, outFile);
    const bytes = await fs.readFile(outFile);
    res.setHeader("Content-Type", "video/mp4");
    res.setHeader("Content-Length", String(bytes.length));
    res.setHeader("X-Remotion-Cache", "MISS");
    console.log(`[remotion-worker] ending-card rendered (${(bytes.length / 1024).toFixed(0)}KB, ${Date.now() - t0}ms)`);
    res.status(200).send(bytes);
  } catch (err) {
    console.error("[remotion-worker] render-ending-card failed:", err);
    res.status(500).json({ error: "render-ending-card failed" });
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true }).catch(() => {});
  }
});

app.listen(PORT, "0.0.0.0", () => {
  const profile = resolveAlphaRenderProfile();
  console.log(
    `[cnsu-remotion-tvcf-worker v6.0] listening on :${PORT} (alphaCodec=${profile.codecTag}, concurrency=${RENDER_CONCURRENCY})`
  );
  ensureBundle()
    .then(() => ensureBrowser().catch((e) => console.warn("[remotion-worker] warm browser deferred:", e?.message || e)))
    .catch((e) => console.warn("[remotion-worker] warmup bundle deferred:", e?.message || e));
});
