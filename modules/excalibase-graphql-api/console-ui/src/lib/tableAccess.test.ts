import { stringify } from 'yaml';
import { describe, expect, it } from 'vitest';
import { ruleOf, type PermissionsDoc } from './docmodel';
import { USER_VARIABLE, type ColumnInfo } from './ruleBuilder';
import { applyTemplate, columnChoice, ownerColumnGuess, saysRows, setColumnChoice, TEMPLATES } from './tableAccess';

const TABLE = 'public.orders';
const OWN = { customer_id: { _eq: USER_VARIABLE } };
const COLUMNS: ColumnInfo[] = [
  { name: 'id', operators: ['_eq'], input: 'number' },
  { name: 'customer_id', operators: ['_eq', '_neq'], input: 'number' },
  { name: 'note', operators: ['_eq', '_like'], input: 'text' },
];
const EMPTY: PermissionsDoc = { tables: [] };
const rule = (doc: PermissionsDoc) => ruleOf(doc, TABLE, 'user');

describe('the five templates', () => {
  it('are exactly five, each with a title and a plain description', () => {
    expect(TEMPLATES.map((template) => template.id)).toEqual(['everyone-reads', 'own-rows', 'read-all-change-own', 'full-access', 'no-access']);
    expect(TEMPLATES.every((template) => template.title !== '' && template.description !== '')).toBe(true);
  });

  it('own rows only limits read, add, change and remove to the owner, with the owner check on writes', () => {
    const result = applyTemplate(EMPTY, TABLE, 'user', 'own-rows', 'customer_id');
    expect(result.ok && rule(result.doc)).toEqual({
      table: TABLE,
      role: 'user',
      select: { filter: OWN, columns: '*' },
      insert: { check: OWN, columns: '*' },
      update: { filter: OWN, check: OWN, columns: '*' },
      delete: { filter: OWN },
    });
  });

  it('everyone reads leaves a role with read of every row and nothing else, dropping what it had', () => {
    const had = applyTemplate(EMPTY, TABLE, 'user', 'full-access', '');
    const result = applyTemplate(had.ok ? had.doc : EMPTY, TABLE, 'user', 'everyone-reads', '');
    expect(result.ok && rule(result.doc)).toEqual({ table: TABLE, role: 'user', select: { filter: {}, columns: '*' } });
  });

  it('read all, change own reads every row and limits the writes to the owner', () => {
    const result = applyTemplate(EMPTY, TABLE, 'user', 'read-all-change-own', 'customer_id');
    const found = result.ok ? rule(result.doc) : null;
    expect(found?.select).toEqual({ filter: {}, columns: '*' });
    expect(found?.update).toEqual({ filter: OWN, check: OWN, columns: '*' });
    expect(found?.delete).toEqual({ filter: OWN });
  });

  it('full access gives every action on every row and column, replacing a narrower rule', () => {
    const narrow = applyTemplate(EMPTY, TABLE, 'user', 'own-rows', 'customer_id');
    const result = applyTemplate(narrow.ok ? narrow.doc : EMPTY, TABLE, 'user', 'full-access', '');
    expect(result.ok && rule(result.doc)?.select).toEqual({ filter: {}, columns: '*' });
    expect(result.ok && rule(result.doc)?.delete).toEqual({ filter: {} });
  });

  it('no access removes the role from the table and leaves other roles alone', () => {
    const both: PermissionsDoc = { tables: [{ table: TABLE, role: 'user', select: { filter: {}, columns: '*' } }, { table: TABLE, role: 'editor', select: { filter: {}, columns: '*' } }] };
    const result = applyTemplate(both, TABLE, 'user', 'no-access', '');
    expect(result.ok && rule(result.doc)).toBeNull();
    expect(result.ok && ruleOf(result.doc, TABLE, 'editor')).not.toBeNull();
  });

  it('refuses an own-rows template without an owner column, and never writes a half rule', () => {
    const result = applyTemplate(EMPTY, TABLE, 'user', 'own-rows', '');
    expect(result).toEqual({ ok: false, problem: 'Pick the column that holds the owner of each row.' });
  });

  it.each(['own-rows', 'read-all-change-own'] as const)('%s shares no object between actions, so a YAML text has no anchors or aliases', (id) => {
    const result = applyTemplate(EMPTY, TABLE, 'user', id, 'customer_id');
    const text = stringify(result.ok ? result.doc : {}, { version: '1.1', lineWidth: 0 });
    expect(text).not.toMatch(/[&*]a\d/);
  });

  it('does not change the document it was given', () => {
    const before = JSON.stringify(EMPTY);
    applyTemplate(EMPTY, TABLE, 'user', 'own-rows', 'customer_id');
    expect(JSON.stringify(EMPTY)).toBe(before);
  });

  it('writes a rules file in the file own words', () => {
    const file: PermissionsDoc = { orders: { user: { select: true } } };
    const result = applyTemplate(file, TABLE, 'user', 'own-rows', 'customer_id');
    const mine = { customer_id: { _eq: '$user' } };
    expect(result.ok && result.doc).toEqual({
      orders: {
        user: {
          select: { where: mine },
          insert: { where: mine, columns: '*' },
          update: { where: mine, check: mine, columns: '*' },
          delete: { where: mine },
        },
      },
    });
  });
});

describe('ownerColumnGuess', () => {
  it('prefers a column that names an owner and falls back to nothing, never to a guess', () => {
    expect(ownerColumnGuess(COLUMNS)).toBe('customer_id');
    expect(ownerColumnGuess([{ name: 'user_id', operators: ['_eq'], input: 'text' }, ...COLUMNS])).toBe('user_id');
    expect(ownerColumnGuess([COLUMNS[0] as ColumnInfo, COLUMNS[2] as ColumnInfo])).toBe('');
  });

  it('ignores a column the engine cannot compare for equality', () => {
    expect(ownerColumnGuess([{ name: 'user_id', operators: ['_like'], input: 'text' }])).toBe('');
  });
});

describe('columns', () => {
  const all = ['id', 'customer_id', 'note'];
  it('reads every column from * and a list as it is', () => {
    expect(columnChoice({ filter: {}, columns: '*' }, all)).toEqual(all);
    expect(columnChoice({ filter: {}, columns: ['id'] }, all)).toEqual(['id']);
    expect(columnChoice({ filter: {} }, all)).toEqual(all);
  });

  it('keeps * when a rule that opens every column is given every column, and writes a list otherwise', () => {
    const start = applyTemplate(EMPTY, TABLE, 'user', 'everyone-reads', '');
    const doc = start.ok ? start.doc : EMPTY;
    const unchanged = setColumnChoice(doc, TABLE, 'user', 'select', all, all);
    expect(unchanged.ok && rule(unchanged.doc)?.select).toEqual({ filter: {}, columns: '*' });
    const some = setColumnChoice(doc, TABLE, 'user', 'select', ['id', 'note'], all);
    expect(some.ok && rule(some.doc)?.select).toEqual({ filter: {}, columns: ['id', 'note'] });
  });

  it('keeps a list a list when every column is ticked again, so columns added later stay closed', () => {
    const listed: PermissionsDoc = { tables: [{ table: TABLE, role: 'user', select: { filter: {}, columns: ['id', 'note'] } }] };
    const result = setColumnChoice(listed, TABLE, 'user', 'select', all, all);
    expect(result.ok && rule(result.doc)?.select).toEqual({ filter: {}, columns: all });
  });

  it('refuses an empty choice instead of writing a rule that opens nothing', () => {
    const result = setColumnChoice(EMPTY, TABLE, 'user', 'select', [], all);
    expect(result.ok).toBe(false);
  });

  it('refuses the delete action, which has no columns', () => {
    expect(setColumnChoice(EMPTY, TABLE, 'user', 'delete', ['id'], all).ok).toBe(false);
  });

  it('keeps the order of the table, whatever order the boxes were ticked in', () => {
    const start = applyTemplate(EMPTY, TABLE, 'user', 'everyone-reads', '');
    const result = setColumnChoice(start.ok ? start.doc : EMPTY, TABLE, 'user', 'select', ['note', 'id'], all);
    expect(result.ok && rule(result.doc)?.select).toEqual({ filter: {}, columns: ['id', 'note'] });
  });
});

describe('saysRows', () => {
  it('says every row for an empty condition and the rule in words for one the builder reads', () => {
    expect(saysRows({}, COLUMNS)).toBe('every row');
    expect(saysRows(OWN, COLUMNS)).toBe('rows where customer_id is the signed-in user');
  });

  it('says a rule written by hand is custom instead of guessing at it', () => {
    expect(saysRows({ _not: { id: { _eq: 1 } } }, COLUMNS)).toBe('the rows a custom rule picks (see Advanced)');
  });
});
