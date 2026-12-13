import { test, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import worker from "../src/index.js";

const fixture = readFileSync(new URL("./fixtures/video.html", import.meta.url), "utf8");
const photoFixture = readFileSync(new URL("./fixtures/photo.html", import.meta.url), "utf8");
const realFetch = globalThis.fetch;
let routes;
let requested;

beforeEach(() => {
  routes = new Map();
  requested = [];
  globalThis.fetch = async (url, init = {}) => {
    requested.push({ url: String(url), cookie: init.headers?.Cookie });
    const route = routes.get(String(url));
    if (!route) return new Response("not routed", { status: 599 });
    return route();
  };
});
afterEach(() => { globalThis.fetch = realFetch; });

const call = (link, { client = "2.0.0", env = {}, method = "GET", images = false } = {}) => {
  const headers = { "CF-Connecting-IP": "192.0.2.1" };
  if (client) headers["X-Grabbit-Client"] = client;
  const u = `https://api.example/v1/resolve?url=${encodeURIComponent(link)}${images ? "&images=1" : ""}`;
  return worker.fetch(new Request(u, { method, headers }), env);
};
const page = (cookies = []) => () => {
  const h = new Headers({ "Content-Type": "text/html" });
  for (const c of cookies) h.append("Set-Cookie", c);
  return new Response(fixture, { status: 200, headers: h });
};
const redirect = (to, cookies = []) => () => {
  const h = new Headers({ Location: to });
  for (const c of cookies) h.append("Set-Cookie", c);
  return new Response(null, { status: 302, headers: h });
};

test("without X-Grabbit-Client the API looks absent", async () => {
  const r = await call("https://www.tiktok.com/@a/video/7000000000000000001", { client: null });
  assert.equal(r.status, 404);
  assert.equal(requested.length, 0);
});

test("other paths are 404", async () => {
  const r = await worker.fetch(new Request("https://api.example/", { headers: { "X-Grabbit-Client": "1" } }), {});
  assert.equal(r.status, 404);
});

test("resolves a video with the page's cookies as download headers", async () => {
  routes.set("https://www.tiktok.com/@_/video/7000000000000000001",
    page(["tt_chain_token=abc; Path=/", "ttwid=1%7Cx; HttpOnly"]));
  const r = await call("https://www.tiktok.com/@someone/video/7000000000000000001?is_from_webapp=1");
  assert.equal(r.status, 200);
  assert.equal(r.headers.get("Cache-Control"), "no-store");
  const body = await r.json();
  assert.equal(body.id, "7000000000000000001");
  assert.equal(body.formats[0].headers.Cookie, "tt_chain_token=abc; ttwid=1%7Cx");
});

test("follows a short link and keeps its cookies", async () => {
  routes.set("https://vm.tiktok.com/ZMabc123/",
    redirect("https://www.tiktok.com/@someone/video/7000000000000000001?_r=1", ["a=1"]));
  routes.set("https://www.tiktok.com/@_/video/7000000000000000001", page(["b=2"]));
  const r = await call("https://vm.tiktok.com/ZMabc123/");
  assert.equal(r.status, 200);
  assert.equal((await r.json()).formats[0].headers.Cookie, "a=1; b=2");
  assert.equal(requested[1].cookie, "a=1");
});

test("a short link to the home page is unavailable", async () => {
  routes.set("https://vm.tiktok.com/ZMdead/", redirect("https://www.tiktok.com/?_r=1"));
  const r = await call("https://vm.tiktok.com/ZMdead/");
  assert.equal(r.status, 404);
  assert.equal((await r.json()).error, "unavailable");
});

test("a short link that leaves TikTok is not followed", async () => {
  routes.set("https://www.tiktok.com/t/ZTabc/", redirect("http://169.254.169.254/latest"));
  const r = await call("https://www.tiktok.com/t/ZTabc/");
  assert.equal(r.status, 422);
  assert.equal((await r.json()).error, "unsupported");
  assert.equal(requested.length, 1);
});

test("non-TikTok links are rejected without any fetch", async () => {
  const r = await call("https://example.com/@a/video/7000000000000000001");
  assert.equal(r.status, 400);
  assert.equal((await r.json()).error, "bad_url");
  assert.equal(requested.length, 0);
});

test("photo posts are unsupported for apps that don't ask for images", async () => {
  const r = await call("https://www.tiktok.com/@a/photo/7000000000000000002");
  assert.equal(r.status, 422);
  assert.equal(requested.length, 0);
  // A /video/ link to a photo post: fetched, still unsupported (alpha.2–6 fall back to yt-dlp).
  routes.set("https://www.tiktok.com/@_/video/7000000000000000002", () => new Response(photoFixture, { status: 200 }));
  const v = await call("https://www.tiktok.com/@a/video/7000000000000000002");
  assert.equal(v.status, 422);
  assert.equal((await v.json()).error, "unsupported");
});

test("photo posts with images=1: pictures and the background sound", async () => {
  routes.set("https://www.tiktok.com/@_/video/7000000000000000002", () => {
    const h = new Headers({ "Content-Type": "text/html" });
    h.append("Set-Cookie", "tt_chain_token=abc; Path=/");
    return new Response(photoFixture, { status: 200, headers: h });
  });
  for (const link of ["https://www.tiktok.com/@a/photo/7000000000000000002", "https://www.tiktok.com/@a/video/7000000000000000002"]) {
    const r = await call(link, { images: true });
    assert.equal(r.status, 200);
    const body = await r.json();
    assert.equal(body.kind, "images");
    assert.deepEqual(body.formats, []);
    assert.equal(body.images.length, 3);
    assert.equal(body.images[0].headers.Cookie, "tt_chain_token=abc");
    assert.equal(body.music.ext, "mp3");
  }
});

test("videos say kind video, also with images=1", async () => {
  routes.set("https://www.tiktok.com/@_/video/7000000000000000001", page());
  const r = await call("https://www.tiktok.com/@a/video/7000000000000000001", { images: true });
  assert.equal((await r.json()).kind, "video");
});

test("blocked or failing upstream → upstream_blocked", async () => {
  routes.set("https://www.tiktok.com/@_/video/7000000000000000001", () => new Response("captcha", { status: 200 }));
  let r = await call("https://www.tiktok.com/@a/video/7000000000000000001");
  assert.equal(r.status, 502);
  assert.equal((await r.json()).error, "upstream_blocked");
  routes.set("https://www.tiktok.com/@_/video/7000000000000000001", () => { throw new TypeError("network"); });
  r = await call("https://www.tiktok.com/@a/video/7000000000000000001");
  assert.equal(r.status, 502);
});

test("rate limit per client IP", async () => {
  const keys = [];
  const env = { RATE_LIMITER: { limit: async ({ key }) => { keys.push(key); return { success: false }; } } };
  const r = await call("https://www.tiktok.com/@a/video/7000000000000000001", { env });
  assert.equal(r.status, 429);
  assert.equal(r.headers.get("Retry-After"), "60");
  assert.deepEqual(keys, ["192.0.2.1"]);
  assert.equal(requested.length, 0);
});

test("only GET", async () => {
  const r = await call("https://www.tiktok.com/@a/video/7000000000000000001", { method: "POST" });
  assert.equal(r.status, 405);
});
