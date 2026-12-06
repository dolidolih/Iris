// 브랜드 이미지 다시 만들기: node render.mjs [출력 폴더]
// 이 폴더의 *.html 을 headless Chromium 으로 찍어 PNG 로 저장한다 (크기는 각 html 의 body 크기).
// PLAYWRIGHT_CORE(playwright-core 의 index.js 경로 또는 패키지 이름), CHROMIUM_PATH 로 실행 환경을 정한다.
// 글꼴: ./fonts/ 에 Pretendard-Bold.otf · Pretendard-Medium.otf · JetBrainsMono-Medium.woff 를 두면 그걸 쓰고, 없으면 CDN 에서 받는다.
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const outDir = path.resolve(process.argv[2] ?? path.join(here, ".."));
const pw = await import(process.env.PLAYWRIGHT_CORE ?? "playwright-core");
const { chromium } = pw.default ?? pw;
const browser = await chromium.launch(process.env.CHROMIUM_PATH ? { executablePath: process.env.CHROMIUM_PATH } : {});
const page = await browser.newPage({ deviceScaleFactor: 1 });
for (const file of fs.readdirSync(here).filter((f) => f.endsWith(".html"))) {
  await page.goto(pathToFileURL(path.join(here, file)).href, { waitUntil: "networkidle" });
  await page.evaluate(() => document.fonts.ready);
  const { width, height } = await page.evaluate(() => ({
    width: document.body.scrollWidth,
    height: document.body.scrollHeight,
  }));
  await page.setViewportSize({ width, height });
  const out = path.join(outDir, file.replace(/\.html$/, ".png"));
  await page.screenshot({ path: out, clip: { x: 0, y: 0, width, height } });
  console.log(`${out} (${width}×${height})`);
}
await browser.close();
