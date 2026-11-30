// The rules file (format B: table, then role, then action) as the console edits it. The console's model is the list
// format's rule, so a file is read into that shape (`listView`) and a changed rule is written back in the file's own words
// (`withRuleInFile`). What a change leaves alone is kept as the person wrote it. The engine still decides what is valid.
import type { PermissionsDoc, Rule } from './docmodel';
import { USER_VARIABLE } from './ruleBuilder';

type Plain = Record<string, unknown>;
type Action = 'select' | 'insert' | 'update' | 'delete';

const ACTIONS: readonly Action[] = ['select', 'insert', 'update', 'delete'];
const LIST_KEYS = new Set(['format', 'projectId', 'jwt', 'tables', 'functions', 'functionPermissions']);
const USER = '$user';
const DEFAULT_SCHEMA = 'public.';
const ENGINE_PREFIX = /^x-excalibase-/i;
const WHERE = 'where';
const ANY_COLUMN = '*';
const PLAIN: Record<Action, Plain> = {
  select: { filter: {}, columns: ANY_COLUMN },
  insert: { check: {}, columns: ANY_COLUMN },
  update: { filter: {}, check: {}, columns: ANY_COLUMN },
  delete: { filter: {} },
};

/** A value the file cannot hold; `rulesCondition` turns it into a message. */
class Unwritable extends Error {}

const isPlain = (value: unknown): value is Plain => value !== null && typeof value === 'object' && !Array.isArray(value);
const same = (left: unknown, right: unknown): boolean => JSON.stringify(left) === JSON.stringify(right);
const qualified = (name: string): string => (name.includes('.') ? name : DEFAULT_SCHEMA + name);
const shortName = (table: string): string => (table.startsWith(DEFAULT_SCHEMA) ? table.slice(DEFAULT_SCHEMA.length) : table);

/**
 * True for a document the engine reads as a rules file: none of the list format's own keys (an empty one is a rules file too).
 * Stricter than the server's `applies` on one point: each table must map to an object. A file where one does not is refused
 * by the server, so no served file differs.
 */
export function isRulesFile(doc: PermissionsDoc): boolean {
  return Object.keys(doc).every((key) => !LIST_KEYS.has(key) && isPlain(doc[key]));
}

/** True when the role holds `all: true` in a rules file: every action, every row, aggregations included. */
export function hasAll(doc: PermissionsDoc, table: string, role: string): boolean {
  if (!isRulesFile(doc)) {
    return false;
  }
  const roles = doc[keyFor(doc, table, role)];
  return isPlain(roles) && isPlain(roles[role]) && roles[role].all === true;
}

// ---- the file's conditions into the list format's ----

const userIn = (value: unknown): unknown => (value === USER ? USER_VARIABLE : value);

function operatorsIn(node: unknown): unknown {
  if (!isPlain(node)) {
    return node;
  }
  return Object.fromEntries(Object.entries(node).map(([operator, value]) => [operator, Array.isArray(value) ? value.map(userIn) : userIn(value)]));
}

const isOperators = (node: Plain): boolean => Object.keys(node).length > 0 && Object.keys(node).every((key) => key.startsWith('_'));

function termIn(node: unknown): unknown {
  if (isPlain(node)) {
    return isOperators(node) ? operatorsIn(node) : conditionIn(node);
  }
  return Array.isArray(node) ? { _in: node.map(userIn) } : { _eq: userIn(node) };
}

function existsIn(node: unknown): unknown {
  if (!isPlain(node)) {
    return node;
  }
  return { ...node, _table: typeof node._table === 'string' ? qualified(node._table) : node._table, _where: conditionIn(node._where) };
}

function conditionIn(node: unknown): unknown {
  if (!isPlain(node)) {
    return node;
  }
  const out: Plain = {};
  for (const [key, value] of Object.entries(node)) {
    if (key === '_and' || key === '_or') {
      out[key] = Array.isArray(value) ? value.map(conditionIn) : value;
    } else if (key === '_not') {
      out[key] = conditionIn(value);
    } else if (key === '_exists') {
      out[key] = existsIn(value);
    } else if (key === USER) {
      out[USER_VARIABLE] = operatorsIn(value);
    } else {
      out[key] = termIn(value);
    }
  }
  return out;
}

// ---- the list format's conditions into the file's ----

function userOut(value: unknown): unknown {
  if (typeof value !== 'string') {
    return value;
  }
  if (value === USER_VARIABLE) {
    return USER;
  }
  if (value.startsWith('$') || ENGINE_PREFIX.test(value)) {
    throw new Unwritable(`"${value}" cannot be written in a rules file: a text that starts with $ is read as a variable there.`);
  }
  return value;
}

function operatorsOut(node: Plain): Plain {
  return Object.fromEntries(Object.entries(node).map(([operator, value]) => [operator, Array.isArray(value) ? value.map(userOut) : userOut(value)]));
}

function termOut(node: unknown): unknown {
  if (!isPlain(node)) {
    return node;
  }
  return isOperators(node) ? operatorsOut(node) : conditionOut(node);
}

function conditionOut(node: unknown): unknown {
  if (!isPlain(node)) {
    return node;
  }
  const out: Plain = {};
  for (const [key, value] of Object.entries(node)) {
    if (key === '_and' || key === '_or') {
      out[key] = Array.isArray(value) ? value.map(conditionOut) : value;
    } else if (key === '_not') {
      out[key] = conditionOut(value);
    } else if (key === '_exists') {
      out[key] = isPlain(value) ? { ...value, _where: conditionOut(value._where) } : value;
    } else if (key === USER_VARIABLE) {
      out[USER] = isPlain(value) ? operatorsOut(value) : value;
    } else if (key.startsWith('$') || ENGINE_PREFIX.test(key)) {
      throw new Unwritable(`"${key}" cannot be written in a rules file.`);
    } else {
      out[key] = termOut(value);
    }
  }
  return out;
}

/** The condition in the file's words, or why the file cannot hold it. */
export function rulesCondition(condition: unknown): { ok: true; value: unknown } | { ok: false; problem: string } {
  try {
    return { ok: true, value: conditionOut(condition) };
  } catch (failure) {
    if (failure instanceof Unwritable) {
      return { ok: false, problem: failure.message };
    }
    throw failure;
  }
}

// ---- one action ----

function presetsIn(set: unknown): unknown {
  return isPlain(set) ? Object.fromEntries(Object.entries(set).map(([column, value]) => [column, userIn(value)])) : set;
}

function presetsOut(set: unknown): unknown {
  return isPlain(set) ? Object.fromEntries(Object.entries(set).map(([column, value]) => [column, userOut(value)])) : set;
}

function actionIn(action: Action, node: unknown): Plain | undefined {
  if (node === true) {
    return structuredClone(PLAIN[action]);
  }
  if (!isPlain(node)) {
    return undefined;
  }
  const filter = conditionIn(node[WHERE] ?? {});
  const check = conditionIn(node.check ?? {});
  const presets = node.set === undefined ? {} : { set: presetsIn(node.set) };
  switch (action) {
    case 'select':
      return {
        filter,
        columns: node.columns ?? ANY_COLUMN,
        ...(node.limit === undefined ? {} : { limit: node.limit }),
        ...(node.aggregations === undefined ? {} : { allowAggregations: node.aggregations }),
      };
    case 'insert':
      return { check: conditionIn(node[WHERE] ?? {}), columns: node.columns, ...presets };
    case 'update':
      return { filter, check, columns: node.columns, ...presets };
    default:
      return { filter };
  }
}

function actionOut(action: Action, rule: Plain): unknown {
  if (same(rule, PLAIN[action])) {
    return true;
  }
  const where = conditionOut(rule.filter ?? {});
  const check = rule.check === undefined || same(rule.check, {}) ? {} : { check: conditionOut(rule.check) };
  const presets = rule.set === undefined ? {} : { set: presetsOut(rule.set) };
  const columns = rule.columns === undefined || rule.columns === ANY_COLUMN ? {} : { columns: rule.columns };
  switch (action) {
    case 'select':
      return {
        where,
        ...columns,
        ...(rule.limit === undefined ? {} : { limit: rule.limit }),
        ...(rule.allowAggregations === undefined ? {} : { aggregations: rule.allowAggregations }),
      };
    case 'insert':
      return { ...(same(rule.check ?? {}, {}) ? {} : { where: conditionOut(rule.check) }), columns: rule.columns, ...presets };
    case 'update':
      return { where, ...check, columns: rule.columns, ...presets };
    default:
      return { where };
  }
}

// ---- one role ----

function roleIn(entry: unknown): Partial<Record<Action, Plain>> {
  if (!isPlain(entry)) {
    return {};
  }
  if (entry.all === true) {
    return { select: { ...PLAIN.select, allowAggregations: true }, insert: PLAIN.insert, update: PLAIN.update, delete: PLAIN.delete };
  }
  const operations: Partial<Record<Action, Plain>> = {};
  for (const action of ACTIONS) {
    const read = entry[action] === undefined ? undefined : actionIn(action, entry[action]);
    if (read !== undefined) {
      operations[action] = read;
    }
  }
  return operations;
}

/** The rules of a rules file in the list format's shape: one per table and role. */
export function listView(doc: PermissionsDoc): Rule[] {
  return Object.entries(doc).flatMap(([name, roles]) =>
    Object.entries(roles as Plain).map(([role, entry]) => ({ table: qualified(name), role, ...roleIn(entry) })),
  );
}

/** The role's entry after a change: what the change left alone stays as written, the rest is written anew. */
function roleOut(entry: unknown, before: Rule, after: Rule): unknown {
  const held = isPlain(entry) ? entry : {};
  if (held.all === true && ACTIONS.every((action) => same(after[action], before[action]))) {
    return entry;
  }
  const out: Plain = {};
  for (const action of ACTIONS) {
    const now = after[action] as Plain | undefined;
    if (now !== undefined) {
      out[action] = held[action] !== undefined && same(now, before[action]) ? held[action] : actionOut(action, now);
    }
  }
  return out;
}

function keyFor(doc: PermissionsDoc, table: string, role: string): string {
  const spellings = Object.keys(doc).filter((name) => qualified(name) === table);
  return spellings.find((name) => role in (doc[name] as Plain)) ?? spellings[0] ?? shortName(table);
}

/** `entries` with the value at `key` replaced, or dropped when `value` is undefined, or added at the end when it is new. */
function withEntry<T>(entries: Record<string, T>, key: string, value: T | undefined): Record<string, T> {
  const out: Record<string, T> = {};
  for (const [name, held] of Object.entries(entries)) {
    const next = name === key ? value : held;
    if (next !== undefined) {
      out[name] = next;
    }
  }
  if (!(key in entries) && value !== undefined) {
    out[key] = value;
  }
  return out;
}

/** The file with one role's rule changed: the same table spelling, the other roles and tables as they were. */
export function withRuleInFile(doc: PermissionsDoc, table: string, role: string, change: (rule: Rule) => Rule): PermissionsDoc {
  const key = keyFor(doc, table, role);
  const roles = (doc[key] ?? {}) as Plain;
  const before: Rule = { table, role, ...roleIn(roles[role]) };
  const after = change(before);
  const entry = ACTIONS.some((action) => after[action] !== undefined) ? roleOut(roles[role], before, after) : undefined;
  const changed = withEntry(roles, role, entry);
  return withEntry(doc as Record<string, unknown>, key, Object.keys(changed).length > 0 ? changed : undefined) as PermissionsDoc;
}
