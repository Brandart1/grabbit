import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import {
  ApiError, cookieHeader, downloadHeaders, isShortLink, isTikTokHost, itemFromPage,
  normalizeCodec, parseInputUrl, postFromPath, resultFromItem,
} from "../src/tiktok.js";

const fixture = readFileSync(new URL("./fixtures/video.html", import.meta.url), "utf8");
const page = (detail) =>
  `<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__" type="application/json">${JSON.stringify({
    __DEFAULT_SCOPE__: { "webapp.video-detail": detail },
  })}</script>`;
const code = (fn) => {
  try { fn(); } catch (e) { assert.ok(e instanceof ApiError, String(e)); return e.code; }
  assert.fail("no error");
};

test("only TikTok hosts", () => {
  assert.ok(isTikTokHost("www.tiktok.com"));
  assert.ok(isTikTokHost("vm.tiktok.com"));
  assert.ok(isTikTokHost("TIKTOK.COM"));
  assert.ok(!isTikTokHost("tiktok.com.evil.example"));
  assert.ok(!isTikTokHost("eviltiktok.com"));
  assert.ok(!isTikTokHost("tiktokcdn.com"));
});

test("parseInputUrl rejects non-TikTok and odd URLs", () => {
  assert.equal(parseInputUrl(" https://www.tiktok.com/@a/video/123456789 ").hostname, "www.tiktok.com");
  assert.equal(parseInputUrl("http://vm.tiktok.com/ZMabc/").protocol, "https:");
  for (const bad of ["", "nope", "ftp://www.tiktok.com/x", "https://youtube.com/watch?v=x",
    "https://www.tiktok.com:8443/@a/video/1", "https://user@www.tiktok.com/x", "https://127.0.0.1/"]) {
    assert.equal(code(() => parseInputUrl(bad)), "bad_url", bad);
  }
});

test("short links", () => {
  assert.ok(isShortLink(new URL("https://vm.tiktok.com/ZMabc123/")));
  assert.ok(isShortLink(new URL("https://vt.tiktok.com/ZSabc123/")));
  assert.ok(isShortLink(new URL("https://www.tiktok.com/t/ZTabc123/")));
  assert.ok(!isShortLink(new URL("https://www.tiktok.com/@a/video/7000000000000000001")));
});

test("postFromPath", () => {
  assert.deepEqual(postFromPath("/@some.user/video/7000000000000000001"), { kind: "video", id: "7000000000000000001" });
  assert.deepEqual(postFromPath("/@some.user/video/7000000000000000001/"), { kind: "video", id: "7000000000000000001" });
  assert.deepEqual(postFromPath("/@some.user/photo/7000000000000000002"), { kind: "photo", id: "7000000000000000002" });
  assert.deepEqual(postFromPath("/v/7000000000000000001.html"), { kind: "video", id: "7000000000000000001" });
  assert.deepEqual(postFromPath("/embed/v2/7000000000000000001"), { kind: "video", id: "7000000000000000001" });
  assert.equal(postFromPath("/@some.user"), null);
  assert.equal(postFromPath("/foryou"), null);
});

test("cookieHeader merges Set-Cookie pairs", () => {
  assert.equal(
    cookieHeader(["ttwid=1%7Cabc; Path=/; HttpOnly", "tt_chain_token=xyz==; path=/; Secure", "bad"], "a=1; ttwid=old"),
    "a=1; ttwid=1%7Cabc; tt_chain_token=xyz==",
  );
  assert.equal(cookieHeader([]), "");
});

test("normalizeCodec", () => {
  assert.equal(normalizeCodec("h264"), "h264");
  assert.equal(normalizeCodec("h265_hvc1"), "h265");
  assert.equal(normalizeCodec("bytevc1"), "h265");
  assert.equal(normalizeCodec(""), "unknown");
});

test("fixture page → result with sorted, de-duplicated formats", () => {
  const headers = downloadHeaders("tt_chain_token=xyz");
  const r = resultFromItem(itemFromPage(fixture), headers);
  assert.equal(r.platform, "tiktok");
  assert.equal(r.id, "7000000000000000001");
  assert.equal(r.title, "Example clip #test");
  assert.equal(r.duration, 10);
  assert.equal(r.thumbnail, "https://p16-sign.tiktokcdn.com/example/cover.jpeg");
  assert.equal(r.uploader, "example_user");
  assert.equal(r.formats.length, 5);
  assert.deepEqual(r.formats.map((f) => [f.codec, f.height, f.bitrate]), [
    ["h265", 1280, 1175403],
    ["h264", 1024, 2240963],
    ["h264", 1024, 1376802],
    ["h264", 1024, 992286],
    ["h265", 1024, 916841],
  ]);
  const top = r.formats[0];
  assert.equal(top.width, 720);
  assert.equal(top.size, 1542130);
  assert.equal(top.ext, "mp4");
  assert.ok(top.url.startsWith("https://v16-webapp-prime.tiktok.com/"));
  assert.equal(top.fallbackUrls.length, 1);
  assert.equal(top.headers.Cookie, "tt_chain_token=xyz");
  assert.equal(top.headers.Referer, "https://www.tiktok.com/");
  assert.match(top.headers["User-Agent"], /Mozilla/);
});

test("playAddr is used when bitrateInfo is empty", () => {
  const item = { id: "1", desc: "", video: { playAddr: "https://v16.tiktok.com/x", width: 720, height: 1280, codecType: "h264", duration: 5 } };
  const r = resultFromItem(item, downloadHeaders(""));
  assert.equal(r.title, null);
  assert.equal(r.formats.length, 1);
  assert.equal(r.formats[0].height, 1280);
  assert.equal(r.formats[0].headers.Cookie, undefined);
});

test("error cases", () => {
  assert.equal(code(() => itemFromPage("<html>captcha</html>")), "upstream_blocked");
  assert.equal(code(() => itemFromPage(page({ statusCode: 10204, statusMsg: "item doesn't exist" }))), "unavailable");
  assert.equal(code(() => itemFromPage(page({ statusCode: 10216 }))), "private");
  assert.equal(code(() => itemFromPage(page({ statusCode: 10222 }))), "private");
  assert.equal(code(() => itemFromPage(page({ statusCode: 0, itemInfo: {} }))), "unavailable");
  const photo = { id: "2", imagePost: { images: [] }, video: {} };
  assert.equal(code(() => resultFromItem(photo, {})), "unsupported");
  assert.equal(code(() => resultFromItem({ id: "3", video: {} }, {})), "unsupported");
});
