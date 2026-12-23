import express from "express";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { bundle } from "@remotion/bundler";
import { renderMedia, selectComposition } from "@remotion/renderer";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.PORT || 8103);

const app = express();
app.use(express.json({ limit: "2mb" }));

let cachedBundleUrl = null;
let bundlingPromise = null;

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

app.get("/health", (_req, res) => {
  res.json({
    status: "ok",
    service: "cnsu-remotion-tvcf-worker",
    bundled: Boolean(cachedBundleUrl),
    templates: ["neon_pop", "studio_frame", "relay_game", "cinema_trailer"],
  });
});

/**
 * 투명 알파(VP9 yuva420p) WebM 모션 오버레이 렌더링 엔드포인트.
 * Body: TvcfOverlayProps ({ template, layer: "behind"|"front", width, height, fps, durationSec, ... })
 * Response: video/webm 바이너리 스트림
 */
app.post("/render-layer", async (req, res) => {
  const props = req.body || {};
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "cnsu-remotion-"));
  const outFile = path.join(tmpDir, `${props.layer === "behind" ? "behind" : "front"}.webm`);
  try {
    const serveUrl = await ensureBundle();
    const browserExecutable = process.env.REMOTION_CHROME_EXECUTABLE || undefined;
    const composition = await selectComposition({
      serveUrl,
      id: "TvcfOverlay",
      inputProps: props,
      browserExecutable,
    });
    await renderMedia({
      composition,
      serveUrl,
      codec: "vp9",
      pixelFormat: "yuva420p",
      imageFormat: "png",
      outputLocation: outFile,
      inputProps: props,
      browserExecutable,
      concurrency: Math.max(1, Math.min(4, os.cpus().length - 1)),
    });
    const bytes = await fs.readFile(outFile);
    res.setHeader("Content-Type", "video/webm");
    res.setHeader("Content-Length", String(bytes.length));
    res.status(200).send(bytes);
  } catch (err) {
    console.error("[remotion-worker] render-layer failed:", err);
    res.status(500).json({ error: String(err?.message || err) });
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true }).catch(() => {});
  }
});

/**
 * 애니메이션 공식 엔딩카드(H.264 MP4) 렌더링 엔드포인트 (v2.1).
 * Body: EndingCardProps ({ width, height, fps, durationSec, badge, headline, subline, cta, accentColor })
 * Response: video/mp4 바이너리 스트림
 */
app.post("/render-ending-card", async (req, res) => {
  const props = req.body || {};
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "cnsu-remotion-end-"));
  const outFile = path.join(tmpDir, "ending-card.mp4");
  try {
    const serveUrl = await ensureBundle();
    const browserExecutable = process.env.REMOTION_CHROME_EXECUTABLE || undefined;
    const composition = await selectComposition({
      serveUrl,
      id: "EndingCard",
      inputProps: props,
      browserExecutable,
    });
    await renderMedia({
      composition,
      serveUrl,
      codec: "h264",
      pixelFormat: "yuv420p",
      crf: 17,
      outputLocation: outFile,
      inputProps: props,
      browserExecutable,
      concurrency: Math.max(1, Math.min(4, os.cpus().length - 1)),
    });
    const bytes = await fs.readFile(outFile);
    res.setHeader("Content-Type", "video/mp4");
    res.setHeader("Content-Length", String(bytes.length));
    res.status(200).send(bytes);
  } catch (err) {
    console.error("[remotion-worker] render-ending-card failed:", err);
    res.status(500).json({ error: String(err?.message || err) });
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true }).catch(() => {});
  }
});

app.listen(PORT, "0.0.0.0", () => {
  console.log(`[cnsu-remotion-tvcf-worker] listening on :${PORT}`);
  ensureBundle().catch((e) => console.warn("[remotion-worker] warmup bundle deferred:", e.message));
});
