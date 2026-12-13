import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import {
  ApiError, cookieHeader, downloadHeaders, isShortLink, isTikTokHost, itemFromPage,
  musicExt, normalizeCodec, parseInputUrl, postFromPath, resultFromItem,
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
  assert.deepEqual(postFromPath("/@/photo/7000000000000000002"), { kind: "photo", id: "7000000000000000002" });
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
  assert.equal(code(() => resultFromItem(photo, {}, { images: true })), "unsupported");
  assert.equal(code(() => resultFromItem({ id: "3", video: {} }, {})), "unsupported");
});

const dashFixture = readFileSync(new URL("./fixtures/video-dash.html", import.meta.url), "utf8");

test("short video: all gears have sound, no videoOnly/audio", () => {
  const r = resultFromItem(itemFromPage(fixture), downloadHeaders(""));
  assert.equal(r.formats.length, 5);
  assert.deepEqual(r.videoOnly, []);
  assert.deepEqual(r.audio, []);
});

test("longer video: DASH gears go to videoOnly, their sound to audio", () => {
  const headers = downloadHeaders("tt_chain_token=xyz");
  const r = resultFromItem(itemFromPage(dashFixture), headers);
  // formats: only files with sound (what app 2.0.0-alpha.2 reads).
  assert.deepEqual(r.formats.map((f) => [f.codec, f.height]), [["h264", 1280]]);
  assert.ok(r.formats[0].url.includes("/example/m/"));
  assert.equal(r.formats[0].audioId, undefined);
  assert.deepEqual(r.videoOnly.map((f) => [f.codec, f.width, f.height, f.bitrate, f.size, f.audioId]), [
    ["h265", 1080, 1920, 1525629, 22304078, "aaaa0000000000000000000000000002"],
    ["h265", 720, 1280, 550771, 9223517, "aaaa0000000000000000000000000002"],
    ["h265", 576, 1024, 471769, 7933318, "aaaa0000000000000000000000000001"],
  ]);
  const v = r.videoOnly[0];
  assert.equal(v.ext, "mp4");
  assert.ok(v.url.includes("/example/d1080/"));
  assert.equal(v.fallbackUrls.length, 2);
  assert.equal(v.headers.Cookie, "tt_chain_token=xyz");
  assert.deepEqual(r.audio.map((a) => [a.id, a.bitrate, a.size, a.ext]), [
    ["aaaa0000000000000000000000000002", 64869, 1326677, "m4a"],
    ["aaaa0000000000000000000000000001", 48992, 999647, "m4a"],
  ]);
  const a = r.audio[0];
  assert.ok(a.url.startsWith("https://v16-webapp-prime.tiktok.com/video/tos/example/audio-high/"));
  assert.deepEqual(a.fallbackUrls.map((u) => new URL(u).hostname), ["v19-webapp-prime.tiktok.com", "www.tiktok.com"]);
  assert.equal(a.headers.Referer, "https://www.tiktok.com/");
});

test("videoOnly needs audio; a DASH-only post without sound is unsupported", () => {
  const item = JSON.parse(JSON.stringify(itemFromPage(dashFixture)));
  item.video.bitrateAudioInfo = [];
  const r = resultFromItem(item, downloadHeaders(""));
  assert.equal(r.formats.length, 1);
  assert.deepEqual(r.videoOnly, []);
  item.video.bitrateInfo = item.video.bitrateInfo.filter((b) => b.Format === "dash");
  delete item.video.playAddr;
  assert.equal(code(() => resultFromItem(item, {})), "unsupported");
});

test("DASH-only post with sound: formats empty, videoOnly + audio", () => {
  const item = JSON.parse(JSON.stringify(itemFromPage(dashFixture)));
  item.video.bitrateInfo = item.video.bitrateInfo.filter((b) => b.Format === "dash");
  delete item.video.playAddr;
  const r = resultFromItem(item, downloadHeaders(""));
  assert.deepEqual(r.formats, []);
  assert.equal(r.videoOnly.length, 3);
  assert.equal(r.audio.length, 2);
});

test("format from VideoExtra when Format is missing; bad VideoExtra is ignored", () => {
  const item = JSON.parse(JSON.stringify(itemFromPage(dashFixture)));
  for (const b of item.video.bitrateInfo) delete b.Format;
  item.video.bitrateInfo[1].VideoExtra = "{not json";
  const r = resultFromItem(item, downloadHeaders(""));
  assert.equal(r.formats.length, 1);
  assert.equal(r.videoOnly.length, 3);
});

const photoFixture = readFileSync(new URL("./fixtures/photo.html", import.meta.url), "utf8");

test("photo post: pictures in order, de-duplicated, https only; sound as music", () => {
  const item = itemFromPage(photoFixture);
  assert.equal(code(() => resultFromItem(item, {})), "unsupported");
  const h = downloadHeaders("tt_chain_token=x");
  const r = resultFromItem(item, h, { images: true });
  assert.equal(r.kind, "images");
  assert.equal(r.id, "7000000000000000002");
  assert.equal(r.title, "Three made-up pictures #test");
  assert.equal(r.uploader, "someone");
  assert.equal(r.duration, 16);
  assert.deepEqual(r.formats, []);
  assert.deepEqual(r.videoOnly, []);
  assert.deepEqual(r.audio, []);
  assert.deepEqual(r.images.map((i) => [i.width, i.height]), [[1290, 824], [1440, 2470], [1080, 1080]]);
  assert.ok(r.images[1].url.includes("/bbb~"));
  assert.equal(r.images[1].fallbackUrls.length, 1);
  assert.equal(r.images[0].headers, h);
  assert.ok(r.thumbnail.includes("/aaa~"));
  assert.equal(r.music.ext, "mp3");
  assert.ok(r.music.url.startsWith("https://v45."));
  assert.equal(r.music.title, "original sound - someone");
});

test("photo post: the largest alternative wins; no sound → music null", () => {
  const item = {
    id: "9", desc: "", imagePost: { images: [{
      imageURL: { urlList: ["https://p16.tiktokcdn.com/small.jpeg"] }, imageWidth: 540, imageHeight: 960,
      alternatives: [{ urlList: ["https://p16.tiktokcdn.com/big.jpeg"], imageWidth: 1080, imageHeight: 1920 }],
    }] }, music: {},
  };
  const r = resultFromItem(item, {}, { images: true });
  assert.equal(r.images[0].url, "https://p16.tiktokcdn.com/big.jpeg");
  assert.equal(r.music, null);
  assert.equal(r.title, null);
  assert.equal(r.thumbnail, "https://p16.tiktokcdn.com/big.jpeg");
});

test("videos carry kind video", () => {
  assert.equal(resultFromItem(itemFromPage(fixture), {}).kind, "video");
});

test("musicExt from the URL's mime_type", () => {
  assert.equal(musicExt("https://v45.tiktokcdn-eu.com/a/?mime_type=audio_mpeg"), "mp3");
  assert.equal(musicExt("https://v45.tiktokcdn-eu.com/a/?mime_type=video_mp4"), "m4a");
  assert.equal(musicExt("https://v45.tiktokcdn-eu.com/a/"), "mp3");
  assert.equal(musicExt("not a url"), "mp3");
});
