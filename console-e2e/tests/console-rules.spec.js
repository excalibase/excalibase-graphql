const fs = require("node:fs");
const path = require("node:path");
const { test, expect } = require("@playwright/test");
const { NEXT } = require("../ports");

// The row-rule builder, driven the way a person drives it, against a real engine on Postgres under the engine's own
// policy. The rule the page saves is checked by asking the engine, never by reading YAML here, and "test as role" runs
// on the server against the real todos table (alice has one row, bob one).
const SECRET = "e2e-admin-secret-0123456789-abcdefghijklmnop";
const ADMIN = NEXT + "/_admin/v1";
const AUTH = { "X-Excalibase-Admin-Secret": SECRET };
const EXAMPLE = fs.readFileSync(path.join(__dirname, "..", "..", "deploy", "standalone", "metadata", "permissions.yaml"), "utf8");
const READ_RULE = "#/permissions/rules%2Fpublic.todos%2Fuser%2Fselect%2Ffilter";
const OWN = { owner_id: { _eq: "X-Excalibase-User-Id" } };

const watchViolations = (page) => page.addInitScript(() => {
  window.__violations = [];
  document.addEventListener("securitypolicyviolation", (event) => {
    window.__violations.push(`${event.violatedDirective} ${event.blockedURI || event.sample || ""}`.trim());
  });
});

async function metadata(request) {
  return (await request.get(ADMIN + "/metadata", { headers: AUTH })).json();
}

async function served(request) {
  const text = (await metadata(request)).document;
  const answer = await (await request.post(ADMIN + "/parse", { headers: { ...AUTH, "Content-Type": "text/plain" }, data: text })).json();
  expect(answer.valid, JSON.stringify(answer)).toBe(true);
  return answer.tree;
}

async function putDocument(request, text) {
  const current = await metadata(request);
  const saved = await request.put(ADMIN + "/metadata", { headers: { ...AUTH, "Content-Type": "text/plain", "If-Match": `"${current.sourceVersion}"` }, data: text });
  expect(saved.status(), await saved.text()).toBe(200);
}

async function signIn(page, hash) {
  await page.goto(NEXT + "/console");
  await page.getByLabel("Admin secret").fill(SECRET);
  await page.getByRole("button", { name: "Sign in" }).click();
  await expect(page.getByRole("navigation", { name: "Console" })).toBeVisible();
  await page.evaluate((value) => { window.location.hash = value; }, hash);
}

test.beforeEach(async ({ request }) => {
  await putDocument(request, EXAMPLE);
});

test("build a rule from tests, try it as the role on the server, save it, and the engine serves it, under the policy", async ({ page, request }) => {
  await watchViolations(page);
  const logged = [];
  page.on("console", (message) => message.type() === "error" && logged.push(message.text()));
  await signIn(page, READ_RULE);

  await expect(page.getByRole("heading", { name: "Row rules" })).toBeVisible();
  await expect(page.getByText("owner_id is the signed-in user")).toBeVisible();
  await expect(page.getByRole("button", { name: "Apply to the draft" })).toBeDisabled();

  await page.getByRole("button", { name: "Add a test" }).first().click();
  await page.getByLabel("Column").nth(1).selectOption("done");
  await page.getByLabel("Value").selectOption("false");
  await expect(page.getByLabel("The rule as the file holds it")).toContainText('"_and":[');
  await page.getByRole("button", { name: "Apply to the draft" }).click();
  await expect(page.getByText("1 unsaved change")).toBeVisible();

  await page.getByLabel("Test with this user id").fill("alice");
  await page.getByRole("button", { name: "Test as user" }).click();
  await expect(page.getByText("1 row came back for user.")).toBeVisible();
  await expect(page.getByRole("cell", { name: "write the rules" })).toBeVisible();
  await expect(page.getByRole("cell", { name: "read the rules" })).toHaveCount(0);
  await page.getByLabel("Test with this user id").fill("nobody");
  await page.getByRole("button", { name: "Test as user" }).click();
  await expect(page.getByText("No rows came back for user.")).toBeVisible();
  expect((await served(request)).tables[0].select.filter).toEqual(OWN);

  await page.getByRole("button", { name: "Save and apply" }).first().click();
  await page.getByRole("dialog").getByRole("button", { name: "Save and apply" }).click();
  await expect(page.getByText(/Saved\. The engine now uses version/)).toBeVisible();
  expect((await served(request)).tables[0].select.filter).toEqual({ _and: [OWN, { done: { _eq: false } }] });
  expect(await page.evaluate(() => window.__violations)).toEqual([]);
  expect(logged).toEqual([]);
});

test("a test the column cannot take is said in words, and a column only offers what its type takes", async ({ page }) => {
  await signIn(page, READ_RULE);
  await page.getByRole("button", { name: "Add a test" }).first().click();
  await page.getByLabel("Column").nth(1).selectOption("owner_id");

  const choices = await page.getByLabel("Comparison").nth(1).locator("option").allTextContents();
  expect(choices).toContain("matches");
  await page.getByLabel("Column").nth(1).selectOption("id");
  expect(await page.getByLabel("Comparison").nth(1).locator("option").allTextContents()).not.toContain("matches");
  await page.getByLabel("Value").fill("abc");
  await expect(page.getByRole("alert")).toContainText("id: enter a number.");
  await expect(page.getByRole("button", { name: "Apply to the draft" })).toBeDisabled();
});

test("the server reads a draft as it reads a save: a refusal says what is wrong, and nothing is served", async ({ request }) => {
  const draft = EXAMPLE.replace("select:", "selct:");
  const headers = { ...AUTH, "Content-Type": "application/json", "X-Excalibase-View-As": "user", "X-Excalibase-View-As-User": "alice" };

  const refused = await request.post(ADMIN + "/data/my-app/graphql", { headers, data: { query: "{ publicTodos { title } }", draftRules: draft } });

  expect(refused.status()).toBe(422);
  expect(await refused.text()).toContain("invalid_draft");
  const unknownColumn = EXAMPLE.replace('"owner_id": {"_eq"', '"nope": {"_eq"');
  const wrong = await request.post(ADMIN + "/data/my-app/graphql", { headers, data: { query: "{ publicTodos { title } }", draftRules: unknownColumn } });
  expect(await wrong.text()).not.toContain("write the rules");
});

test("a rule the builder cannot show is left alone and pointed to the YAML", async ({ page, request }) => {
  const hard = EXAMPLE.replace('{"owner_id": {"_eq": "X-Excalibase-User-Id"}}\n      columns: "*"', '{"_not": {"done": {"_eq": true}}}\n      columns: "*"');
  await putDocument(request, hard);
  await signIn(page, READ_RULE);

  await expect(page.getByText(/uses something the builder does not show/)).toBeVisible();
  await expect(page.getByRole("link", { name: "Open the YAML view" })).toBeVisible();
  await expect(page.getByLabel("Column")).toHaveCount(0);
});

// A rules file (format B) is read and written in its own format: YAML stays YAML with its comments, JSON stays JSON,
// and the engine reads what the console saved as the same rules.
const FILE_B_YAML = `# who reads what
todos:
  user:
    select: { where: { owner_id: $user } }   # own todos only
    delete: { where: { owner_id: $user } }
`;
const OWN_B = { owner_id: "$user" };

async function applyNotDone(page) {
  await page.getByRole("button", { name: "Add a test" }).first().click();
  await page.getByLabel("Column").nth(1).selectOption("done");
  await page.getByLabel("Value").selectOption("false");
  await page.getByRole("button", { name: "Apply to the draft" }).click();
  await expect(page.getByText("1 unsaved change")).toBeVisible();
  await page.getByRole("button", { name: "Save and apply" }).first().click();
  await page.getByRole("dialog").getByRole("button", { name: "Save and apply" }).click();
  await expect(page.getByText(/Saved\. The engine now uses version/)).toBeVisible();
}

test("a rules file in YAML shows its rule, and a rule built on it is saved as YAML with the comments kept", async ({ page, request }) => {
  await putDocument(request, FILE_B_YAML);
  await signIn(page, READ_RULE);

  await expect(page.getByText("owner_id is the signed-in user")).toBeVisible();
  await expect(page.getByLabel("The rule as the file holds it")).toContainText('where: {"owner_id":{"_eq":"$user"}}');
  await applyNotDone(page);

  const text = (await metadata(request)).document;
  expect(text).toContain("# who reads what");
  expect(text).toContain("# own todos only");
  expect(text).not.toContain("tables");
  expect(text.trimStart().startsWith("{")).toBe(false);
  expect(await served(request)).toEqual({
    todos: { user: {
      select: { where: { _and: [{ owner_id: { _eq: "$user" } }, { done: { _eq: false } }] } },
      delete: { where: OWN_B }
    } }
  });
});

test("a rules file in JSON is saved as JSON", async ({ page, request }) => {
  await putDocument(request, JSON.stringify({ todos: { user: { select: { where: OWN_B } } } }, null, 2));
  await signIn(page, READ_RULE);

  await expect(page.getByText("owner_id is the signed-in user")).toBeVisible();
  await applyNotDone(page);

  const text = (await metadata(request)).document;
  expect(text.trimStart().startsWith("{")).toBe(true);
  expect(JSON.parse(text)).toEqual({ todos: { user: { select: { where: { _and: [{ owner_id: { _eq: "$user" } }, { done: { _eq: false } }] } } } } });
});

test("a rule in a rules file that the builder cannot show is left as it is", async ({ page, request }) => {
  await putDocument(request, "todos:\n  user:\n    select: { where: { _not: { done: true } } }\n");
  await signIn(page, READ_RULE);

  await expect(page.getByText(/uses something the builder does not show/)).toBeVisible();
  await expect(page.getByRole("link", { name: "Open the YAML view" })).toBeVisible();
  await expect(page.getByLabel("Column")).toHaveCount(0);
});

test("on a rules file, which carries no project, a rule is tried as a role with the project the engine names", async ({ page, request }) => {
  await putDocument(request, FILE_B_YAML);
  expect((await metadata(request)).projectId).toBe("my-app");
  await signIn(page, READ_RULE);

  await expect(page.getByText("owner_id is the signed-in user")).toBeVisible();
  await page.getByLabel("Test with this user id").fill("alice");
  await page.getByRole("button", { name: "Test as user" }).click();
  await expect(page.getByText("1 row came back for user.")).toBeVisible();
  await expect(page.getByText(/names no project/)).toHaveCount(0);
});

test("a rules file whose last rule is removed in the grid is still a rules file after the next change", async ({ page, request }) => {
  await putDocument(request, "todos:\n  user:\n    select: true\n");
  await signIn(page, "#/permissions/%40user");

  await page.getByRole("button", { name: /user can read todos: All rows/ }).click();
  await page.getByRole("button", { name: /user can read todos: None/ }).waitFor();
  await page.getByRole("button", { name: /user can insert todos: None/ }).click();
  await page.getByRole("button", { name: "Save and apply" }).first().click();
  await page.getByRole("dialog").getByRole("button", { name: "Save and apply" }).click();
  await expect(page.getByText(/Saved\. The engine now uses version/)).toBeVisible();

  const text = (await metadata(request)).document;
  expect(text).not.toContain("tables");
  expect(await served(request)).toEqual({ todos: { user: { insert: true } } });
});

test("the grid shows a role with all as everything, not as a rule written by hand", async ({ page, request }) => {
  await putDocument(request, "todos:\n  admin:\n    all: true\n");
  await signIn(page, "#/permissions/%40admin");

  await expect(page.getByRole("button", { name: /admin can read todos: All rows \(all: every action, aggregations included\)/ })).toBeVisible();
  await expect(page.getByRole("button", { name: /admin can delete todos: All rows/ })).toBeVisible();
});
