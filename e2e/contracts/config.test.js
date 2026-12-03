const fs = require('fs');
const path = require('path');
const { CASES } = require('./lib/configCases');
const { removeAll } = require('./lib/containers');
const catalog = require('./fixtures/config-catalog.json');
// Keys the engine reads that predate this guard running (it looked for application.yaml, which the Micronaut engine does not have).
// The list only shrinks: add a new key to the catalog, never here.
const backlog = require('./fixtures/config-catalog-backlog.json').keys;
// The 77 keys the backlog held when it was frozen. Never edit this file: the backlog may only lose keys from it.
const frozenBacklog = require('./fixtures/config-catalog-backlog-frozen.json').keys;

// Five cold engines at once on a CI runner left some first requests past the 30s limit; two keep each start well inside it.
const CONCURRENCY = Number(process.env.CONTRACT_CONFIG_CONCURRENCY || 2);
const outcomes = {};

async function runAll(cases) {
  const queue = [...cases];
  const worker = async () => {
    for (let next = queue.shift(); next; next = queue.shift()) {
      const [name, run] = next;
      outcomes[name] = await run().catch((error) => ({ error: error.message.split('\n')[0] }));
    }
  };
  await Promise.all(Array.from({ length: CONCURRENCY }, worker));
}

beforeAll(() => runAll(CASES), 900000);
afterAll(removeAll);

describe('every documented environment variable form takes effect', () => {
  test.each(CASES.map(([name, , expected]) => [name, expected]))('%s', (name, expected) => {
    expect(outcomes[name]).toEqual(expected);
  });
});

describe('the catalog of keys', () => {
  test('every property has its relaxed environment form and any explicit alias, with no duplicates', () => {
    const properties = catalog.entries.map((entry) => entry.property);
    expect(new Set(properties).size).toBe(properties.length);
    catalog.entries.forEach((entry) => {
      expect(entry.envForms).toContain(entry.property.replace(/[^A-Za-z0-9]/g, '_').toUpperCase());
    });
  });

  // Reads the Spring sources of the engine; skipped on a build that does not have them.
  const root = path.join(__dirname, '..', '..', 'modules');
  const yaml = path.join(root, 'excalibase-graphql-api', 'src', 'main', 'resources', 'application.yml');
  const sources = fs.existsSync(yaml) ? javaFiles(root) : [];
  const maybe = sources.length ? test : test.skip;

  maybe('every environment placeholder in application.yaml and every @Value key is in the catalog', () => {
    const known = new Set(catalog.entries.flatMap((entry) => [entry.property, ...entry.envForms]));
    const yamlEnv = [...fs.readFileSync(yaml, 'utf8').matchAll(/\$\{([A-Z][A-Z0-9_]*)[:}]/g)].map((match) => match[1]);
    const valueKeys = sources.flatMap((file) => [...fs.readFileSync(file, 'utf8').matchAll(/@Value\("\$\{([a-z][a-z0-9.\-]*)[:}]/g)].map((match) => match[1]));
    const used = new Set([...yamlEnv, ...valueKeys]);
    expect([...used].filter((key) => !known.has(key) && !backlog.includes(key))).toEqual([]);
  });

  test('the backlog does not grow: every key in it is one of the frozen 77', () => {
    expect(frozenBacklog).toHaveLength(77);
    expect(backlog.filter((key) => !frozenBacklog.includes(key))).toEqual([]);
  });

  maybe('the backlog lists only keys that are still missing from the catalog and still read', () => {
    const known = new Set(catalog.entries.flatMap((entry) => [entry.property, ...entry.envForms]));
    const yamlEnv = [...fs.readFileSync(yaml, 'utf8').matchAll(/\$\{([A-Z][A-Z0-9_]*)[:}]/g)].map((match) => match[1]);
    const valueKeys = sources.flatMap((file) => [...fs.readFileSync(file, 'utf8').matchAll(/@Value\("\$\{([a-z][a-z0-9.\-]*)[:}]/g)].map((match) => match[1]));
    const used = new Set([...yamlEnv, ...valueKeys]);
    expect(backlog.filter((key) => known.has(key) || !used.has(key))).toEqual([]);
  });
});

function javaFiles(directory) {
  return fs.readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const target = path.join(directory, entry.name);
    if (entry.isDirectory()) return entry.name === 'test' || entry.name === 'target' || entry.name === 'node_modules' ? [] : javaFiles(target);
    return target.endsWith('.java') ? [target] : [];
  });
}
