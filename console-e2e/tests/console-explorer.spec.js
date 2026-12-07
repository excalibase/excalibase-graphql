const { test, expect } = require("@playwright/test");
const ports = require("../ports");
const { NEXT } = ports;

// The API explorer in a real browser, under the engine's real policy, against a real engine and database: GraphiQL with
// its explorer, the REST tab, and the role picker. A write made while viewing as a role is refused by the engine, which
// is checked by reading the table back as service.
const SECRET = "e2e-admin-secret-0123456789-abcdefghijklmnop";
const ADMIN = NEXT + "/_admin/v1";
const AUTH = { "X-Excalibase-Admin-Secret": SECRET };
const TODOS = ADMIN + "/data/my-app/graphql";

const watchViolations = (page) => page.addInitScript(() => {
  window.__violations = [];
  document.addEventListener("securitypolicyviolation", (event) => {
    window.__violations.push(`${event.violatedDirective} ${event.blockedURI || event.sample || ""}`.trim());
  });
});

async function signIn(page, hash) {
  await page.goto(NEXT + "/console");
  await page.getByLabel("Admin secret").fill(SECRET);
  await page.getByRole("button", { name: "Sign in" }).click();
  await expect(page.getByRole("navigation", { name: "Console" })).toBeVisible();
  await page.evaluate((value) => { window.location.hash = value; }, hash);
}

async function typeQuery(page, text) {
  const editor = page.locator(".graphiql-query-editor .CodeMirror");
  await editor.click();
  await page.keyboard.press("Control+A");
  await page.keyboard.press("Delete");
  await page.keyboard.insertText(text);
}

const titlesAsService = async (request) => (await (await request.post(TODOS, { headers: AUTH, data: { query: "{ publicTodos { title } }" } })).text());

test("GraphiQL and its explorer load under the real policy, run a query, and keep nothing in the browser", async ({ page }) => {
  await watchViolations(page);
  const logged = [];
  page.on("console", (message) => message.type() === "error" && logged.push(message.text()));
  const outside = [];
  page.on("request", (request) => { if (!request.url().startsWith(NEXT)) outside.push(request.url()); });
  await signIn(page, "#/explorer");

  await expect(page.locator(".graphiql-container")).toBeVisible();
  await typeQuery(page, "{ publicTodos { title } }");
  await page.getByRole("button", { name: /Execute query/ }).click();
  await expect(page.locator(".graphiql-response")).toContainText("write the rules");

  await page.getByRole("button", { name: /Show GraphiQL Explorer/ }).click();
  await expect(page.locator(".graphiql-explorer-root")).toContainText("publicTodos");

  expect(await page.evaluate(() => window.__violations)).toEqual([]);
  expect(logged).toEqual([]);
  expect(outside).toEqual([]);
  expect(await page.evaluate(() => Object.keys(window.localStorage))).toEqual([]);
  expect(await page.evaluate(() => Object.keys(window.sessionStorage).filter((key) => key.startsWith("graphiql")))).toEqual([]);
});

test("viewing as a role in GraphiQL: the role's own schema, and a mutation refused by the engine that changes nothing", async ({ page, request }) => {
  await signIn(page, "#/explorer");
  await expect(page.locator(".graphiql-container")).toBeVisible();

  await page.getByLabel("View as").selectOption("user");
  await expect(page.getByRole("status")).toContainText("Viewing as user");
  await typeQuery(page, 'mutation { createPublicTodos(input: { owner_id: "mallory", title: "planted-by-a-viewer" }) { id } }');
  await page.getByRole("button", { name: /Execute query/ }).click();

  await expect(page.locator(".graphiql-response")).toContainText("view_as_read_only");
  expect(await titlesAsService(request)).not.toContain("planted-by-a-viewer");
});

test("the REST tab lists the engine's document, tries a request as service, and as a role shows the writes off", async ({ page, request }) => {
  await watchViolations(page);
  await signIn(page, "#/explorer/rest");
  const operations = page.getByRole("list", { name: "REST operations" });

  await expect(operations.getByText("List todos")).toBeVisible();
  const list = operations.getByRole("listitem").filter({ hasText: "List todos" });
  await list.getByLabel("select").fill("title");
  await list.getByRole("button", { name: "Send" }).click();
  await expect(list.getByText("200", { exact: true })).toBeVisible();
  await expect(list).toContainText("write the rules");

  await page.getByLabel("View as").selectOption("user");
  const create = operations.getByRole("listitem").filter({ hasText: "Create todos" });
  await expect(create.getByRole("button", { name: "Send" })).toBeDisabled();
  await expect(operations.getByRole("listitem").filter({ hasText: "List todos" }).getByRole("button", { name: "Send" })).toBeEnabled();
  expect(await page.evaluate(() => window.__violations)).toEqual([]);

  const refused = await request.post(ADMIN + "/data/my-app/rest/todos", { headers: { ...AUTH, "X-Excalibase-View-As": "user" }, data: { owner_id: "x", title: "planted-over-rest" } });
  expect(refused.status()).toBe(403);
  expect(await titlesAsService(request)).not.toContain("planted-over-rest");
});

// The example's user role reads its own todos only: alice has "write the rules", bob "read the rules".
const ALICE = "write the rules";
const BOB = "read the rules";

test("the data browser as a role and a user id shows only that user's rows; with no id, the engine says which variable is missing", async ({ page }) => {
  await watchViolations(page);
  await signIn(page, "#/data/public.todos");
  await expect(page.getByRole("table", { name: "Rows of todos" })).toBeVisible();

  await page.getByLabel("View as").selectOption("user");
  await expect(page.getByRole("alert")).toContainText("no session variable x-excalibase-user-id");
  await page.getByLabel("User id").fill("alice");
  await page.getByLabel("User id").press("Enter");

  await expect(page.getByRole("status")).toContainText("Viewing as user with user id alice");
  await expect(page.getByRole("cell", { name: ALICE })).toBeVisible();
  await expect(page.getByRole("cell", { name: BOB })).toHaveCount(0);
  expect(await page.evaluate(() => window.__violations)).toEqual([]);
});

test("the REST and GraphQL tabs run as the role and the user id typed", async ({ page }) => {
  await signIn(page, "#/explorer/rest");
  const operations = page.getByRole("list", { name: "REST operations" });
  await expect(operations.getByText("List todos")).toBeVisible();
  await page.getByLabel("View as").selectOption("user");
  await page.getByLabel("User id").fill("alice");
  await page.getByLabel("User id").press("Enter");
  await expect(page.getByRole("status")).toContainText("with user id alice");

  const list = operations.getByRole("listitem").filter({ hasText: "List todos" });
  await list.getByLabel("select").fill("title");
  await list.getByRole("button", { name: "Send" }).click();
  await expect(list.getByText("200", { exact: true })).toBeVisible();
  await expect(list).toContainText(ALICE);
  await expect(list).not.toContainText(BOB);

  await page.getByRole("link", { name: "GraphQL" }).click();
  await expect(page.locator(".graphiql-container")).toBeVisible();
  await typeQuery(page, "{ publicTodos { title } }");
  await page.getByRole("button", { name: /Execute query/ }).click();
  await expect(page.locator(".graphiql-response")).toContainText(ALICE);
  await expect(page.locator(".graphiql-response")).not.toContainText(BOB);
});

test("the explorer needs the secret, and on the public port the view-as header grants nothing", async ({ request }) => {
  const asRole = { "X-Excalibase-View-As": "user", "X-Excalibase-View-As-User": "alice" };
  const publicPort = `http://localhost:${ports.next.port}`;
  expect((await request.post(TODOS, { headers: asRole, data: { query: "{ publicTodos { id } }" } })).status()).toBe(401);
  expect((await request.get(ADMIN + "/data/my-app/rest/todos", { headers: asRole })).status()).toBe(401);
  const open = await request.post(publicPort + "/my-app/graphql", { headers: asRole, data: { query: "{ publicTodos { title } }" } });
  expect(await open.text()).not.toContain("write the rules");
  expect((await request.get(publicPort + "/_admin/v1/data/my-app/rest/todos", { headers: { ...AUTH, ...asRole } })).status()).toBe(404);
});

test("the docs pane, the completion list and the hover render descriptions under Trusted Types with no violation", async ({ page }) => {
  await watchViolations(page);
  const logged = [];
  page.on("console", (message) => message.type() === "error" && logged.push(message.text()));
  page.on("pageerror", (error) => logged.push(error.message));
  await signIn(page, "#/explorer");
  await expect(page.locator(".graphiql-container")).toBeVisible();

  await page.getByRole("button", { name: /Show Documentation Explorer/ }).click();
  await expect(page.getByText("A GraphQL schema provides a root type")).toBeVisible();
  await page.getByRole("link", { name: "String", exact: true }).click();
  await expect(page.locator(".graphiql-markdown-description").first()).toBeVisible();

  await typeQuery(page, "{ publicTodos @include(if: true) { id } }");
  await page.locator(".graphiql-query-editor .cm-atom, .graphiql-query-editor .cm-meta").filter({ hasText: "include" }).first().hover();
  await expect(page.locator(".CodeMirror-info")).toContainText("include");

  await typeQuery(page, "{ publicTodos { ");
  await page.keyboard.press("Control+Space");
  await expect(page.locator(".CodeMirror-hints")).toContainText("title");
  // Only __typename carries a description; which item is highlighted first is not fixed, so step to it by name.
  const active = page.locator(".CodeMirror-hints li.CodeMirror-hint-active");
  for (let step = 0; step < 5 && !(await active.textContent()).includes("__typename"); step++) {
    await page.keyboard.press("ArrowDown");
  }
  await expect(active).toHaveText("__typename");
  await expect(page.locator(".CodeMirror-hint-information")).toContainText("The name of the current Object type at runtime.");

  expect(await page.evaluate(() => window.__violations)).toEqual([]);
  expect(logged).toEqual([]);
});
