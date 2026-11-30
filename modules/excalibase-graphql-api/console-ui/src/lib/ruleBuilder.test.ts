import { describe, expect, it } from 'vitest';
import {
  addTo,
  changeItem,
  choicesFor,
  emptyGroup,
  fromRule,
  newTest,
  readRule,
  ruleLine,
  sentence,
  setMode,
  toRule,
  USER_VARIABLE,
  type ColumnInfo,
  type Group,
  type Test,
} from './ruleBuilder';

const NUMBER_OPS = ['_eq', '_neq', '_gt', '_gte', '_lt', '_lte', '_in', '_nin', '_is_null'];
const COLUMNS: ColumnInfo[] = [
  { name: 'id', operators: NUMBER_OPS, input: 'number' },
  { name: 'owner_id', operators: ['_eq', '_neq', '_in', '_nin', '_is_null'], input: 'text' },
  { name: 'status', operators: [...NUMBER_OPS, '_like', '_nlike'], input: 'text' },
  { name: 'done', operators: ['_eq', '_neq', '_is_null'], input: 'boolean' },
];

const test = (overrides: Partial<Test>): Test => ({ ...newTest('id'), choice: 'eq', value: '1', ...overrides });
const group = (mode: 'and' | 'or', ...items: Group['items']): Group => ({ ...emptyGroup(mode), items });

describe('choicesFor', () => {
  it('turns the operators a column takes into choices, with the null test as two', () => {
    expect(choicesFor(['_eq', '_neq', '_is_null'])).toEqual(['eq', 'neq', 'empty', 'filled']);
    expect(choicesFor(['_eq', '_like'])).toEqual(['eq', 'like']);
  });

  it('offers nothing for a column that takes nothing, and ignores a name it does not know', () => {
    expect(choicesFor([])).toEqual([]);
    expect(choicesFor(['_eq', '_regex'])).toEqual(['eq']);
  });
});

describe('toRule', () => {
  it('writes one test as a column comparison', () => {
    expect(toRule(group('and', test({ column: 'id', choice: 'gte', value: '7' })), COLUMNS)).toEqual({ ok: true, rule: { id: { _gte: 7 } } });
  });

  it('writes the signed-in user as the engine variable, not as text the person typed', () => {
    const result = toRule(group('and', test({ column: 'owner_id', choice: 'eq', user: true, value: 'ignored' })), COLUMNS);

    expect(result).toEqual({ ok: true, rule: { owner_id: { _eq: USER_VARIABLE } } });
  });

  it('joins several tests with _and, and an or group with _or', () => {
    const tests = [test({ column: 'id', value: '1' }), test({ column: 'status', value: 'open' })];

    expect(toRule(group('and', ...tests), COLUMNS)).toEqual({ ok: true, rule: { _and: [{ id: { _eq: 1 } }, { status: { _eq: 'open' } }] } });
    expect(toRule(group('or', ...tests), COLUMNS)).toEqual({ ok: true, rule: { _or: [{ id: { _eq: 1 } }, { status: { _eq: 'open' } }] } });
  });

  it('nests groups', () => {
    const inner = group('or', test({ column: 'status', value: 'open' }), test({ column: 'status', value: 'new' }));
    const result = toRule(group('and', test({ column: 'owner_id', user: true }), inner), COLUMNS);

    expect(result).toEqual({
      ok: true,
      rule: { _and: [{ owner_id: { _eq: USER_VARIABLE } }, { _or: [{ status: { _eq: 'open' } }, { status: { _eq: 'new' } }] }] },
    });
  });

  it('writes no tests as every row, only at the top', () => {
    expect(toRule(emptyGroup('and'), COLUMNS)).toEqual({ ok: true, rule: {} });
    const result = toRule(group('and', test({}), emptyGroup('or')), COLUMNS);

    expect(result).toEqual({ ok: false, problems: ['A group has no tests. Add one or remove the group.'] });
  });

  it('reads a list for is one of, trimming and dropping blanks', () => {
    const result = toRule(group('and', test({ column: 'status', choice: 'in', value: ' open, new ,,closed ' })), COLUMNS);

    expect(result).toEqual({ ok: true, rule: { status: { _in: ['open', 'new', 'closed'] } } });
    expect(toRule(group('and', test({ column: 'status', choice: 'in', value: ' , ' })), COLUMNS)).toEqual({
      ok: false,
      problems: ['status: enter at least one value.'],
    });
  });

  it('writes the empty tests as _is_null', () => {
    expect(toRule(group('and', test({ column: 'status', choice: 'empty' })), COLUMNS)).toEqual({ ok: true, rule: { status: { _is_null: true } } });
    expect(toRule(group('and', test({ column: 'status', choice: 'filled' })), COLUMNS)).toEqual({ ok: true, rule: { status: { _is_null: false } } });
  });

  it('writes a value as the column takes it: a number, a boolean, or text', () => {
    expect(toRule(group('and', test({ column: 'done', value: 'true' })), COLUMNS)).toEqual({ ok: true, rule: { done: { _eq: true } } });
    expect(toRule(group('and', test({ column: 'id', value: '2.5' })), COLUMNS)).toEqual({ ok: true, rule: { id: { _eq: 2.5 } } });
    expect(toRule(group('and', test({ column: 'id', value: '9007199254740993' })), COLUMNS)).toEqual({
      ok: true,
      rule: { id: { _eq: '9007199254740993' } },
    });
    expect(toRule(group('and', test({ column: 'status', value: '12' })), COLUMNS)).toEqual({ ok: true, rule: { status: { _eq: '12' } } });
  });

  it('refuses, in words, what the column cannot take', () => {
    expect(toRule(group('and', test({ column: 'id', value: 'abc' })), COLUMNS)).toEqual({ ok: false, problems: ['id: enter a number.'] });
    expect(toRule(group('and', test({ column: 'done', value: 'yes' })), COLUMNS)).toEqual({ ok: false, problems: ['done: enter true or false.'] });
    expect(toRule(group('and', test({ column: 'id', choice: 'like', value: '1' })), COLUMNS)).toEqual({
      ok: false,
      problems: ['id cannot be tested with "matches".'],
    });
    expect(toRule(group('and', test({ column: '' })), COLUMNS)).toEqual({ ok: false, problems: ['Pick a column for every test.'] });
    expect(toRule(group('and', test({ column: 'nope' })), COLUMNS)).toEqual({ ok: false, problems: ['nope is not a column of this table.'] });
    expect(toRule(group('and', test({ column: 'status', value: '' })), COLUMNS)).toEqual({ ok: false, problems: ['status: enter a value.'] });
  });

  it('allows the signed-in user only with is and is not', () => {
    const result = toRule(group('and', test({ column: 'id', choice: 'gt', user: true })), COLUMNS);

    expect(result).toEqual({ ok: false, problems: ['id: the signed-in user can only be compared with "is" or "is not".'] });
  });

  it('names every problem once', () => {
    const result = toRule(group('and', test({ column: 'id', value: 'x' }), test({ column: 'done', value: 'maybe' })), COLUMNS);

    expect(result).toEqual({ ok: false, problems: ['id: enter a number.', 'done: enter true or false.'] });
  });
});

describe('fromRule', () => {
  it('reads what toRule writes', () => {
    const original = group(
      'and',
      test({ column: 'owner_id', user: true }),
      group('or', test({ column: 'status', choice: 'in', value: 'a, b' }), test({ column: 'done', value: 'false' })),
    );
    const written = toRule(original, COLUMNS);
    if (!written.ok) {
      throw new Error('expected a rule');
    }

    const again = fromRule(written.rule);

    expect(again).not.toBeNull();
    expect(toRule(again as Group, COLUMNS)).toEqual(written);
  });

  it('reads every row as an empty group', () => {
    expect(fromRule({})?.items).toEqual([]);
  });

  it('reads several keys as and, and several operators on one column as several tests', () => {
    const read = fromRule({ id: { _gt: 1, _lt: 9 }, status: { _is_null: false } });

    expect(read?.mode).toBe('and');
    expect(read?.items.map((item) => (item.kind === 'test' ? `${item.column}:${item.choice}:${item.value}` : 'group'))).toEqual([
      'id:gt:1',
      'id:lt:9',
      'status:filled:',
    ]);
  });

  it('recognises the signed-in user', () => {
    const read = fromRule({ owner_id: { _eq: USER_VARIABLE } });

    expect(read?.items[0]).toMatchObject({ kind: 'test', column: 'owner_id', choice: 'eq', user: true });
  });

  it.each([
    ['a relationship', { author: { name: { _eq: 'a' } } }],
    ['_not', { _not: { id: { _eq: 1 } } }],
    ['_exists', { _exists: { _table: 'public.x', _where: {} } }],
    ['a session variable', { 'X-Excalibase-Aal': { _eq: 'aal2' } }],
    ['another variable as a value', { owner_id: { _eq: 'X-Excalibase-Org' } }],
    ['a null value', { id: { _eq: null } }],
    ['an unknown operator', { id: { _regex: 'a' } }],
    ['text, not an object', 'id = 1'],
    ['a list under _and that is not a list', { _and: { id: { _eq: 1 } } }],
  ])('gives up on %s, so it is never half shown', (_name, rule) => {
    expect(fromRule(rule)).toBeNull();
  });

  it('gives up on _and or _or beside another key', () => {
    expect(fromRule({ _and: [{ id: { _eq: 1 } }], status: { _eq: 'a' } })).toBeNull();
  });
});

describe('sentence', () => {
  it('says a rule in words', () => {
    const rule = group(
      'and',
      test({ column: 'owner_id', user: true }),
      group('or', test({ column: 'status', choice: 'in', value: 'open, new' }), test({ column: 'done', choice: 'empty' })),
    );

    expect(sentence(rule)).toBe('owner_id is the signed-in user and (status is one of open, new or done is empty)');
  });

  it('says every row for no tests', () => {
    expect(sentence(emptyGroup('and'))).toBe('every row');
  });
});

describe('ruleLine', () => {
  it('writes the rule as the line the permissions text holds', () => {
    expect(ruleLine('filter', { owner_id: { _eq: USER_VARIABLE } })).toBe('filter: {"owner_id":{"_eq":"X-Excalibase-User-Id"}}');
    expect(ruleLine('check', {})).toBe('check: {}');
  });
});

describe('changeItem and addTo', () => {
  const first = test({ column: 'id' });
  const second = test({ column: 'status' });
  const inner = group('or', second);
  const root = group('and', first, inner);

  it('changes one item deep in the tree and leaves the tree it was given alone', () => {
    const before = JSON.stringify(root);

    const next = changeItem(root, second.id, (item) => ({ ...(item as Test), value: 'open' }));

    expect(((next.items[1] as Group).items[0] as Test).value).toBe('open');
    expect(JSON.stringify(root)).toBe(before);
  });

  it('removes an item when the change gives nothing back', () => {
    const next = changeItem(root, first.id, () => null);

    expect(next.items).toEqual([inner]);
  });

  it('adds an item to the group with the given id, the top one included', () => {
    const added = newTest('done');

    expect(addTo(root, root.id, added).items.at(-1)).toBe(added);
    expect((addTo(root, inner.id, added).items[1] as Group).items.at(-1)).toBe(added);
  });
});

describe('setMode', () => {
  it('switches the top group or a group inside it between all and any', () => {
    const inner = group('and', test({}));
    const root = group('and', inner);

    expect(setMode(root, root.id, 'or').mode).toBe('or');
    expect((setMode(root, inner.id, 'or').items[0] as Group).mode).toBe('or');
    expect(root.mode).toBe('and');
  });
});

describe('readRule: a rule is shown only when writing it back gives the same rule', () => {
  const same = (rule: unknown) => {
    const read = readRule(rule, COLUMNS);
    expect(read).not.toBeNull();
    expect(toRule(read as Group, COLUMNS)).toEqual({ ok: true, rule });
  };

  it.each([
    ['every row', {}],
    ['a number', { id: { _eq: 5 } }],
    ['text', { status: { _eq: 'open' } }],
    ['a boolean', { done: { _eq: true } }],
    ['the user', { owner_id: { _eq: USER_VARIABLE } }],
    ['a list', { status: { _in: ['a', 'b'] } }],
    ['a null test', { status: { _is_null: false } }],
    ['and', { _and: [{ id: { _eq: 1 } }, { status: { _eq: 'x' } }] }],
    ['or inside and', { _and: [{ id: { _eq: 1 } }, { _or: [{ done: { _eq: true } }, { status: { _eq: 'x' } }] }] }],
    ['a single test', { id: { _gt: 1 } }],
  ])('shows %s and writes it back unchanged', (_name, rule) => same(rule));

  it.each([
    ['a list value holding a comma', { status: { _in: ['a,b'] } }],
    ['a list value that is empty text', { status: { _in: ['', 'x'] } }],
    ['a list value with spaces around it', { status: { _in: [' a'] } }],
    ['a number where the column takes text', { status: { _eq: 5 } }],
    ['text where the column takes a number', { id: { _eq: '5' } }],
    ['two operators on one column', { id: { _gt: 1, _lt: 5 } }],
    ['two columns in one object', { id: { _eq: 1 }, status: { _eq: 'x' } }],
    ['an unknown column', { nope: { _eq: 1 } }],
    ['an operator the column does not take', { id: { _like: '1' } }],
    ['an empty text value', { status: { _eq: '' } }],
    ['a single-item and', { _and: [{ id: { _eq: 1 } }] }],
  ])('leaves %s as it is, never rewriting it', (_name, rule) => {
    expect(readRule(rule, COLUMNS)).toBeNull();
  });
});
