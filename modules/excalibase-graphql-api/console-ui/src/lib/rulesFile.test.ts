import { parse } from 'yaml';
import { describe, expect, it } from 'vitest';
import {
  allows,
  conditionOf,
  describeChanges,
  isCustom,
  isEverything,
  serializeLike,
  rolesOf,
  ruleOf,
  ruleText,
  serialize,
  setCondition,
  setOperation,
  tableKeysOf,
  writableProblem,
  type PermissionsDoc,
} from './docmodel';
import { hiddenColumns, tableCount } from './roles';
import { readRule, USER_VARIABLE, type ColumnInfo } from './ruleBuilder';
import { patchYaml, treesEqual } from './yamlPatch';

const OWN = { owner_id: { _eq: USER_VARIABLE } };
const COLUMNS: ColumnInfo[] = [
  { name: 'owner_id', operators: ['_eq', '_neq', '_in', '_is_null'], input: 'text' },
  { name: 'published', operators: ['_eq', '_neq'], input: 'boolean' },
  { name: 'status', operators: ['_eq', '_in', '_nin'], input: 'text' },
];
const FILE: PermissionsDoc = {
  todos: {
    user: {
      select: { where: { owner_id: '$user' }, columns: ['id', 'title'] },
      insert: { columns: ['title'], set: { owner_id: '$user' } },
      delete: { where: { owner_id: '$user' } },
    },
    admin: { all: true },
  },
  'shop.items': { anon: { select: true } },
};
const YAML_FILE = `# who reads what
todos:
  user:
    select: { where: { owner_id: $user }, columns: [id, title] }   # own rows only
    delete: { where: { owner_id: $user } }
  admin:
    all: true
`;
const yamlTree = (text: string): PermissionsDoc => parse(text, { version: '1.1' }) as PermissionsDoc;
const roleOfTodos = (doc: PermissionsDoc, role: string) => (doc.todos as Record<string, unknown>)[role];

describe('reading a rules file (format B) as the console reads rules', () => {
  it('lists its roles and the tables it names, a bare table name being the public schema', () => {
    expect(rolesOf(FILE)).toEqual(['admin', 'anon', 'user']);
    expect(tableKeysOf([], FILE)).toEqual(['public.todos', 'shop.items']);
  });

  it('reads a role rule as the list format holds it, with $user as the user variable', () => {
    expect(ruleOf(FILE, 'public.todos', 'user')?.select).toEqual({ filter: OWN, columns: ['id', 'title'] });
    expect(ruleOf(FILE, 'public.todos', 'user')?.insert).toEqual({ check: {}, columns: ['title'], set: { owner_id: USER_VARIABLE } });
    expect(conditionOf(FILE, 'public.todos', 'user', 'select', 'filter')).toEqual(OWN);
    expect(conditionOf(FILE, 'public.todos', 'user', 'update', 'filter')).toBeUndefined();
  });

  it('reads true as every row and column, and all as every action', () => {
    expect(allows(FILE, 'shop.items', 'anon', 'select')).toBe(true);
    expect(isCustom(FILE, 'shop.items', 'anon', 'select')).toBe(false);
    expect(allows(FILE, 'public.todos', 'admin', 'delete')).toBe(true);
    expect(allows(FILE, 'public.todos', 'admin', 'update')).toBe(true);
    expect(allows(FILE, 'shop.items', 'anon', 'delete')).toBe(false);
  });

  it('knows which columns a role cannot read and how many tables a role has', () => {
    expect(hiddenColumns(FILE, 'public.todos', 'user', ['id', 'title', 'secret'])).toEqual(['secret']);
    expect(tableCount(FILE, 'user')).toBe(1);
  });

  it('reads the shorthand conditions: a bare value, a list and several keys, the last of which the builder leaves as is', () => {
    const doc: PermissionsDoc = { todos: { user: { select: { where: { published: true, status: ['open', 'new'], owner_id: '$user' } } } } };

    const read = conditionOf(doc, 'public.todos', 'user', 'select', 'filter');

    expect(read).toEqual({ published: { _eq: true }, status: { _in: ['open', 'new'] }, owner_id: { _eq: USER_VARIABLE } });
    expect(readRule(read, COLUMNS)).toBeNull();
  });

  it('shows a shorthand condition when writing it back gives the same rule', () => {
    for (const where of [{ published: true }, { status: ['open', 'new'] }, { owner_id: '$user' }]) {
      const doc: PermissionsDoc = { todos: { user: { select: { where } } } };
      expect(readRule(conditionOf(doc, 'public.todos', 'user', 'select', 'filter'), COLUMNS)).not.toBeNull();
    }
  });

  it('reads $user inside operators, in a list and under the $user key', () => {
    const doc: PermissionsDoc = { todos: { user: { select: { where: { owner_id: { _eq: '$user' }, editor: { _in: ['$user', 'x'] }, $user: { _eq: 'u1' } } } } } };

    expect(conditionOf(doc, 'public.todos', 'user', 'select', 'filter')).toEqual({
      owner_id: { _eq: USER_VARIABLE },
      editor: { _in: [USER_VARIABLE, 'x'] },
      [USER_VARIABLE]: { _eq: 'u1' },
    });
  });

  it('leaves a rule the builder cannot show as it is: a relation, _not, _exists, or the $user key', () => {
    const hard = [{ _not: { published: true } }, { author: { name: { _like: 'a%' } } }, { _exists: { _table: 'other', _where: {} } }, { $user: { _eq: 'u1' } }];
    for (const where of hard) {
      const doc: PermissionsDoc = { todos: { user: { select: { where } } } };
      expect(readRule(conditionOf(doc, 'public.todos', 'user', 'select', 'filter'), COLUMNS)).toBeNull();
    }
  });
});

describe('editing a rules file keeps it a rules file', () => {
  it('writes a builder rule as where, with $user, and never adds a tables key', () => {
    const next = setCondition(FILE, 'public.todos', 'user', 'select', 'filter', { _and: [OWN, { published: { _eq: true } }] });

    expect('tables' in next).toBe(false);
    expect(roleOfTodos(next, 'user')).toEqual({
      select: { where: { _and: [{ owner_id: { _eq: '$user' } }, { published: { _eq: true } }] }, columns: ['id', 'title'] },
      insert: { columns: ['title'], set: { owner_id: '$user' } },
      delete: { where: { owner_id: '$user' } },
    });
  });

  it('writes the check of an insert as where and the check of an update as check', () => {
    const inserted = setCondition(FILE, 'public.todos', 'user', 'insert', 'check', { published: { _eq: true } });
    const updated = setCondition(FILE, 'public.todos', 'user', 'update', 'check', OWN);

    expect((roleOfTodos(inserted, 'user') as { insert: unknown }).insert).toEqual({ columns: ['title'], set: { owner_id: '$user' }, where: { published: { _eq: true } } });
    expect((roleOfTodos(updated, 'user') as { update: unknown }).update).toEqual({ where: {}, check: { owner_id: { _eq: '$user' } }, columns: '*' });
  });

  it('writes an update without a check key when its check is every row', () => {
    const doc: PermissionsDoc = { todos: { user: { update: { where: {}, columns: ['title'] } } } };

    const next = setCondition(doc, 'public.todos', 'user', 'update', 'filter', OWN);

    expect(roleOfTodos(next, 'user')).toEqual({ update: { where: { owner_id: { _eq: '$user' } }, columns: ['title'] } });
  });

  it('leaves the other roles, tables and actions exactly as they were', () => {
    const next = setCondition(FILE, 'public.todos', 'user', 'select', 'filter', {});

    expect(roleOfTodos(next, 'admin')).toEqual({ all: true });
    expect(next['shop.items']).toEqual(FILE['shop.items']);
    expect((roleOfTodos(next, 'user') as { delete: unknown }).delete).toEqual({ where: { owner_id: '$user' } });
  });

  it('never changes the document it was given', () => {
    const before = JSON.stringify(FILE);

    setCondition(FILE, 'public.todos', 'user', 'select', 'filter', {});
    setOperation(FILE, 'public.todos', 'admin', 'select', false);

    expect(JSON.stringify(FILE)).toBe(before);
  });

  it('ticks an operation as true, in a table named by its short name when it is public', () => {
    const next = setOperation(FILE, 'public.posts', 'anon', 'select', true);

    expect(next.posts).toEqual({ anon: { select: true } });
    expect(setOperation(FILE, 'shop.orders', 'anon', 'select', true)['shop.orders']).toEqual({ anon: { select: true } });
  });

  it('writes into the key the file already uses for a table, whichever spelling it has', () => {
    const doc: PermissionsDoc = { 'public.todos': { user: { select: true } } };

    const next = setOperation(doc, 'public.todos', 'user', 'delete', true);

    expect(next['public.todos']).toEqual({ user: { select: true, delete: true } });
    expect('todos' in next).toBe(false);
  });

  it('removes a role, then a table, once its last operation is unticked', () => {
    const next = setOperation(FILE, 'shop.items', 'anon', 'select', false);

    expect('shop.items' in next).toBe(false);
    expect(next.todos).toEqual(FILE.todos);
  });

  it('is still a rules file after its last rule is removed, so the next change is written in the same format', () => {
    const only: PermissionsDoc = { todos: { user: { select: true } } };

    const emptied = setOperation(only, 'public.todos', 'user', 'select', false);
    const again = setOperation(emptied, 'public.todos', 'user', 'delete', true);

    expect(emptied).toEqual({});
    expect(again).toEqual({ todos: { user: { delete: true } } });
    expect('tables' in again).toBe(false);
  });

  it('turns all into the actions that stay when one is unticked', () => {
    const next = setOperation(FILE, 'public.todos', 'admin', 'select', false);

    expect(roleOfTodos(next, 'admin')).toEqual({ insert: true, update: true, delete: true });
  });

  it('keeps all when an operation is ticked that it already holds', () => {
    expect(roleOfTodos(setOperation(FILE, 'public.todos', 'admin', 'delete', true), 'admin')).toEqual({ all: true });
  });

  it('is told apart from the list format by its keys, so a list document is written as before', () => {
    const list: PermissionsDoc = { projectId: 'p', tables: [] };

    expect(setOperation(list, 'public.todos', 'user', 'select', true).tables).toHaveLength(1);
  });

  it('asks about a value the file cannot hold: a text that starts with $', () => {
    expect(writableProblem(FILE, { status: { _eq: '$5' } })).toMatch(/\$5/);
    expect(writableProblem(FILE, { status: { _in: ['a', '$b'] } })).toMatch(/\$b/);
    expect(writableProblem(FILE, OWN)).toBeNull();
    expect(writableProblem({ tables: [] }, { status: { _eq: '$5' } })).toBeNull();
  });

  it('shows the rule as the file holds it: where, and $user', () => {
    expect(ruleText(FILE, 'select', 'filter', OWN)).toBe('where: {"owner_id":{"_eq":"$user"}}');
    expect(ruleText(FILE, 'update', 'check', OWN)).toBe('check: {"owner_id":{"_eq":"$user"}}');
    expect(ruleText(FILE, 'insert', 'check', OWN)).toBe('where: {"owner_id":{"_eq":"$user"}}');
    expect(ruleText({ tables: [] }, 'select', 'filter', OWN)).toBe(`filter: {"owner_id":{"_eq":"${USER_VARIABLE}"}}`);
  });
});

describe('a rules file in its own format', () => {
  it('stays JSON when the text is JSON', () => {
    const next = setCondition(FILE, 'public.todos', 'user', 'select', 'filter', { published: { _eq: true } });

    expect(JSON.parse(serialize(next))).toEqual(next);
    expect(serialize(next)).not.toContain('tables');
  });

  it('stays YAML, with its comments, when the text is YAML', () => {
    const next = setCondition(yamlTree(YAML_FILE), 'public.todos', 'user', 'select', 'filter', { published: { _eq: true } });

    const patched = patchYaml(YAML_FILE, next) as string;

    expect(treesEqual(yamlTree(patched), next)).toBe(true);
    expect(patched).toContain('# who reads what');
    expect(patched).toContain('# own rows only');
    expect(patched).not.toContain('tables');
    expect(patched.trimStart().startsWith('{')).toBe(false);
  });

  it('adds a role to a YAML file as a role under its table', () => {
    const next = setOperation(yamlTree(YAML_FILE), 'public.todos', 'anon', 'select', true);

    const patched = patchYaml(YAML_FILE, next) as string;

    expect(treesEqual(yamlTree(patched), next)).toBe(true);
    expect(yamlTree(patched).todos).toMatchObject({ anon: { select: true } });
  });
});

describe('what a save changes in a rules file', () => {
  it('lists the role and table that changed, not the table names as unknown keys', () => {
    const next = setCondition(FILE, 'public.todos', 'user', 'select', 'filter', {});

    const lines = describeChanges(FILE, next);

    expect(lines.map((line) => line.text)).toEqual(['user · public.todos: ~ select']);
  });

  it('lists a gained operation as a gain', () => {
    const lines = describeChanges(FILE, setOperation(FILE, 'public.todos', 'user', 'update', true));

    expect(lines.map((line) => line.text)).toEqual(['user · public.todos: + update']);
  });

  it('does not list a change of spelling only', () => {
    const respelled: PermissionsDoc = { ...FILE, 'shop.items': { anon: { select: { where: {}, columns: '*' } } } };

    expect(describeChanges(FILE, respelled)).toEqual([]);
  });
});

describe('a role that has all', () => {
  it('is told apart from a rule written by hand: it is every action, aggregations included', () => {
    expect(isEverything(FILE, 'public.todos', 'admin')).toBe(true);
    expect(isEverything(FILE, 'public.todos', 'user')).toBe(false);
    expect(isEverything(FILE, 'shop.items', 'anon')).toBe(false);
    expect(isEverything({ tables: [] }, 'public.todos', 'admin')).toBe(false);
  });
});

describe('writing a document anew keeps its format', () => {
  it('writes JSON for a JSON text', () => {
    expect(JSON.parse(serializeLike('{"a":1}', FILE))).toEqual(FILE);
  });

  it('writes YAML for a YAML text, so a YAML file never turns into JSON', () => {
    const written = serializeLike(YAML_FILE, FILE);

    expect(written.trimStart().startsWith('{')).toBe(false);
    expect(yamlTree(written)).toEqual(FILE);
  });

  it('writes YAML in which a $-value and the role names on and y stay text', () => {
    const doc: PermissionsDoc = { todos: { on: { select: { where: { a: '$user', b: 'no' } } }, y: { delete: true } } };

    expect(yamlTree(serializeLike(YAML_FILE, doc))).toEqual(doc);
  });
});

describe('the parts of a rules file the console carries through unchanged', () => {
  const rowLimit: PermissionsDoc = { todos: { user: { select: { where: {}, columns: ['id'], limit: 10, aggregations: true } } } };
  const selectOf = (doc: PermissionsDoc) => (roleOfTodos(doc, 'user') as { select: unknown }).select;

  it('keeps the row limit and the aggregations of a select whose where is edited', () => {
    const next = setCondition(rowLimit, 'public.todos', 'user', 'select', 'filter', OWN);

    expect(selectOf(next)).toEqual({ where: { owner_id: { _eq: '$user' } }, columns: ['id'], limit: 10, aggregations: true });
  });

  it('keeps aggregations switched off, as written', () => {
    const off: PermissionsDoc = { todos: { user: { select: { where: {}, columns: ['id'], aggregations: false } } } };

    expect(selectOf(setCondition(off, 'public.todos', 'user', 'select', 'filter', OWN))).toEqual({
      where: { owner_id: { _eq: '$user' } },
      columns: ['id'],
      aggregations: false,
    });
  });

  it('writes the aggregations of all as they are when one action of it is unticked', () => {
    const next = setOperation(FILE, 'public.todos', 'admin', 'delete', false);

    expect(roleOfTodos(next, 'admin')).toEqual({ select: { where: {}, aggregations: true }, insert: true, update: true });
  });

  it('reads the where of an insert as the check of the new row', () => {
    const doc: PermissionsDoc = { todos: { user: { insert: { columns: ['title'], where: { owner_id: '$user' } } } } };

    expect(conditionOf(doc, 'public.todos', 'user', 'insert', 'check')).toEqual(OWN);
    expect(ruleOf(doc, 'public.todos', 'user')?.insert).toEqual({ check: OWN, columns: ['title'] });
  });

  it('reads _not, and _exists with a table named in full', () => {
    const doc: PermissionsDoc = {
      todos: { user: { select: { where: { _not: { published: true }, _exists: { _table: 'other', _where: { owner_id: '$user' } } } } } },
    };

    expect(conditionOf(doc, 'public.todos', 'user', 'select', 'filter')).toEqual({
      _not: { published: { _eq: true } },
      _exists: { _table: 'public.other', _where: { owner_id: { _eq: USER_VARIABLE } } },
    });
  });

  it('writes the user-id key as $user and refuses any other session variable', () => {
    expect(ruleText(FILE, 'select', 'filter', { [USER_VARIABLE]: { _eq: 'u1' } })).toBe('where: {"$user":{"_eq":"u1"}}');
    expect(writableProblem(FILE, { [USER_VARIABLE]: { _eq: 'u1' } })).toBeNull();
    expect(writableProblem(FILE, { 'X-Excalibase-Role': { _eq: 'admin' } })).toMatch(/X-Excalibase-Role/);
    expect(writableProblem(FILE, { $other: { _eq: 'x' } })).toMatch(/\$other/);
  });

  it('writes a table that holds two spellings of one name into the spelling that holds the role', () => {
    const doc: PermissionsDoc = { todos: { user: { select: true } }, 'public.todos': { admin: { select: true } } };

    const next = setOperation(doc, 'public.todos', 'admin', 'delete', true);

    expect(next['public.todos']).toEqual({ admin: { select: true, delete: true } });
    expect(next.todos).toEqual({ user: { select: true } });
    expect(setOperation(doc, 'public.todos', 'editor', 'select', true).todos).toEqual({ user: { select: true }, editor: { select: true } });
  });

  it('is not a rules file when a table does not map to an object, which the server refuses too', () => {
    expect(rolesOf({ todos: 5 } as unknown as PermissionsDoc)).toEqual([]);
    expect(setOperation({ todos: 5 } as unknown as PermissionsDoc, 'public.x', 'user', 'select', true).tables).toHaveLength(1);
  });
});
