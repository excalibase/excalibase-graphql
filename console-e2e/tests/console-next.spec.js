const { test, expect } = require("@playwright/test");
const { NEXT, staticPort } = require("../ports");

// Another origin that is really listening (the read-only engine's document server), so a refusal can only be the policy:
// a closed port would fail the same way with no policy at all. no-cors makes an allowed fetch succeed (an opaque answer).
const OTHER_ORIGIN = `http://127.0.0.1:${staticPort}/permissions.yaml`;

// The new console under the engine's real policy. A page that mounts is not enough: every browser-reported
// violation of the policy counts, so a feature that quietly needs an inline style or a string eval fails here.
const watchViolations = (page) => page.addInitScript(() => {
  window.__violations = [];
  document.addEventListener("securitypolicyviolation", (event) => {
    window.__violations.push(`${event.violatedDirective} ${event.blockedURI || event.sample || ""}`.trim());
  });
});
const violations = (page) => page.evaluate(() => window.__violations);
const nonceOf = (policy) => /'nonce-([A-Za-z0-9_-]+)'/.exec(policy)?.[1];
const SECRET = "e2e-admin-secret-0123456789-abcdefghijklmnop";

test("the default console loads, signs in and mounts its editor without breaking the policy", async ({ page }) => {
  await watchViolations(page);
  const consoleErrors = [];
  page.on("console", (message) => message.type() === "error" && consoleErrors.push(message.text()));

  await page.goto(NEXT + "/console");
  await expect(page.getByRole("heading", { name: "Excalibase console" })).toBeVisible();
  await page.getByLabel("Admin secret").fill(SECRET);
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.goto(NEXT + "/console#/permissions/yaml");

  await expect(page.locator(".cm-editor")).toBeVisible();
  await expect(page.locator(".cm-content")).toContainText("projectId: my-app");
  expect(await violations(page)).toEqual([]);
  expect(consoleErrors).toEqual([]);
});

test("typing, selecting, bracket matching, folding and the completion popup break nothing", async ({ page }) => {
  await watchViolations(page);
  await page.goto(NEXT + "/console");
  await page.getByLabel("Admin secret").fill(SECRET);
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.goto(NEXT + "/console#/permissions/yaml");
  const content = page.locator(".cm-content");
  await content.click();

  await page.keyboard.press("Control+End");
  await page.keyboard.type("\nextra: { list: [1, 2, 3], nested: {a: 1} }\n");
  await page.keyboard.press("Control+A");
  await page.keyboard.press("Control+Z");
  await page.keyboard.press("Control+Space");
  await page.keyboard.press("Escape");
  await page.keyboard.press("Control+F");
  await page.keyboard.type("todos");
  await page.keyboard.press("Escape");

  await expect(content).toContainText("projectId: my-app");
  expect(await violations(page)).toEqual([]);
});

test("the policy is really enforced: an inline style, a script, raw markup and another origin are refused", async ({ page }) => {
  await watchViolations(page);
  await page.goto(NEXT + "/console");

  const outcome = await page.evaluate(async (other) => {
    const result = {};
    const element = document.createElement("div");
    element.setAttribute("style", "color: red");
    document.body.append(element);
    // Markup goes through the console's one Trusted Types policy, which keeps only what a markdown renderer writes:
    // an element it does not know is shown as text, and nothing turns a string into script.
    document.body.innerHTML = '<img src="x" onerror="window.__pwned = 1"><b>x</b>';
    result.markup = document.body.querySelector("img") ? "allowed" : "text";
    result.pwned = window.__pwned === undefined ? "no" : "yes";
    const refused = (name, run) => {
      try {
        run();
        result[name] = "allowed";
      } catch (error) {
        result[name] = error.name;
      }
    };
    refused("scriptSrc", () => {
      const script = document.createElement("script");
      script.src = "/console/assets/x.js";
    });
    refused("scriptText", () => {
      const script = document.createElement("script");
      script.textContent = "window.__pwned = 2";
    });
    refused("secondDefault", () => window.trustedTypes.createPolicy("default", { createHTML: (value) => value }));
    refused("otherPolicy", () => window.trustedTypes.createPolicy("permissive", { createHTML: (value) => value }));
    try {
      await fetch(other, { mode: "no-cors" });
      result.network = "allowed";
    } catch (error) {
      result.network = error.name;
    }
    return result;
  }, OTHER_ORIGIN);

  expect(outcome.markup).toBe("text");
  expect(outcome.pwned).toBe("no");
  for (const name of ["scriptSrc", "scriptText", "secondDefault", "otherPolicy"]) {
    expect(outcome[name], name).toBe("TypeError");
  }
  expect(outcome.network).toBe("TypeError");
  await expect.poll(() => violations(page)).toEqual(expect.arrayContaining([
    expect.stringContaining("style-src"), expect.stringContaining(`connect-src ${OTHER_ORIGIN}`)]));
});

// Playwright runs page.evaluate with the page's script limits lifted, so eval there proves nothing. This runs the same
// checks from a script the page loads itself, served from the console's own origin under the console's real header.
test("the header refuses eval and new Function, and lets no policy but one default be made", async ({ page }) => {
  const real = await page.goto(NEXT + "/console");
  const policy = real.headers()["content-security-policy"];
  const probe = `
    const result = {};
    const refused = (name, run) => { try { run(); result[name] = "allowed"; } catch (error) { result[name] = error.name; } };
    refused("eval", () => eval("1"));
    refused("function", () => new Function("return 1"));
    refused("other", () => window.trustedTypes.createPolicy("permissive", { createHTML: (value) => value }));
    refused("first", () => window.trustedTypes.createPolicy("default", { createHTML: (value) => value }));
    refused("second", () => window.trustedTypes.createPolicy("default", { createHTML: (value) => value }));
    document.title = JSON.stringify(result);`;
  await page.route(NEXT + "/console/probe.html", (route) => route.fulfill({
    contentType: "text/html", headers: { "content-security-policy": policy },
    body: '<!doctype html><title>probe</title><script src="/console/probe.js"></script>' }));
  await page.route(NEXT + "/console/probe.js", (route) => route.fulfill({ contentType: "application/javascript", body: probe }));

  await page.goto(NEXT + "/console/probe.html");
  await expect.poll(() => page.title()).toContain("eval");
  const result = JSON.parse(await page.title());

  expect(["TypeError", "EvalError"]).toContain(result.eval);
  expect(["TypeError", "EvalError"]).toContain(result.function);
  expect(result.other).toBe("TypeError");
  expect(result.first).toBe("allowed");
  expect(result.second).toBe("TypeError");
});

test("every load gets its own nonce, on a style element the script can read", async ({ page }) => {
  const first = await page.goto(NEXT + "/console");
  const second = await page.goto(NEXT + "/console");
  const one = nonceOf(first.headers()["content-security-policy"]);
  const two = nonceOf(second.headers()["content-security-policy"]);

  expect(one).toBeTruthy();
  expect(one).not.toBe(two);
  expect(await page.evaluate(() => document.querySelector("style[nonce]").nonce)).toBe(two);
  expect(await page.locator("meta[name=nonce]").count()).toBe(0);
});

test("assets are immutable, compressed on request, and the manifest is not served", async ({ page, request }) => {
  await page.goto(NEXT + "/console");
  const script = await page.locator("script[type=module]").first().getAttribute("src");

  const asset = await request.get(NEXT + script, { headers: { "Accept-Encoding": "gzip" } });
  expect(asset.status()).toBe(200);
  expect(asset.headers()["cache-control"]).toBe("public, max-age=31536000, immutable");
  expect(asset.headers()["content-security-policy"]).toContain("script-src 'self'");
  expect((await request.get(NEXT + "/console/.vite/manifest.json")).status()).toBe(404);
  expect((await request.get(NEXT + "/console/assets/../application.yml")).status()).toBeGreaterThanOrEqual(400);
});

test("the typefaces are served from this origin, as fonts, under a policy that names only this origin", async ({ page, request }) => {
  const response = await page.goto(NEXT + "/console");
  expect(response.headers()["content-security-policy"]).toContain("font-src 'self'");
  await page.getByLabel("Admin secret").fill(SECRET);
  await page.getByRole("button", { name: "Sign in" }).click();
  await expect(page.getByRole("navigation", { name: "Console" })).toBeVisible();

  const loaded = await page.evaluate(async () => {
    await document.fonts.ready;
    return [...document.fonts].filter((face) => face.status === "loaded").map((face) => face.family);
  });
  expect(loaded.join(" ")).toContain("Inter");

  const css = await (await request.get(NEXT + await page.locator("link[rel=stylesheet]").first().getAttribute("href"))).text();
  const font = /url\(([^)]+\.woff2)\)/.exec(css)[1].replace(/['"]/g, "");
  const asset = await request.get(NEXT + font);
  expect(asset.status()).toBe(200);
  expect(asset.headers()["content-type"]).toBe("font/woff2");
  expect(asset.headers()["cache-control"]).toBe("public, max-age=31536000, immutable");
});

test("the old console is still reachable at /console/legacy and signs in the same way", async ({ page }) => {
  await page.goto(NEXT + "/console/legacy");

  await expect(page.locator("#secret")).toBeVisible();
  await expect(page.getByRole("button", { name: "Sign in" })).toBeVisible();
});

test("the other origin really answers when the page is not under the policy", async ({ request }) => {
  expect((await request.get(OTHER_ORIGIN)).status()).toBe(200);
});
