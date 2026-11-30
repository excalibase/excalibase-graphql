// The visual row-rule builder's model and its two-way translation to the engine's rule grammar. It only builds and reads
// text a person sees: the engine still reads every rule it is given and decides whether it is valid.

/** The session variable the engine fills with the signed-in user's id. */
export const USER_VARIABLE = 'X-Excalibase-User-Id';

export type Choice = 'eq' | 'neq' | 'gt' | 'gte' | 'lt' | 'lte' | 'in' | 'nin' | 'like' | 'nlike' | 'empty' | 'filled';
export type Input = 'number' | 'boolean' | 'text';

export interface Test {
  kind: 'test';
  id: string;
  column: string;
  choice: Choice;
  value: string;
  /** Compare with the signed-in user instead of a typed value. */
  user: boolean;
}

export interface Group {
  kind: 'group';
  id: string;
  mode: 'and' | 'or';
  items: Item[];
}

export type Item = Test | Group;

/** What the engine says a column takes: the operators of its type and the kind of value. */
export interface ColumnInfo {
  name: string;
  operators: string[];
  input: Input;
}

export type Built = { ok: true; rule: Record<string, unknown> } | { ok: false; problems: string[] };

export const CHOICE_TEXT: Record<Choice, string> = {
  eq: 'is',
  neq: 'is not',
  gt: 'is greater than',
  gte: 'is at least',
  lt: 'is less than',
  lte: 'is at most',
  in: 'is one of',
  nin: 'is none of',
  like: 'matches',
  nlike: 'does not match',
  empty: 'is empty',
  filled: 'is not empty',
};

const OPERATOR_OF: Record<Exclude<Choice, 'empty' | 'filled'>, string> = {
  eq: '_eq',
  neq: '_neq',
  gt: '_gt',
  gte: '_gte',
  lt: '_lt',
  lte: '_lte',
  in: '_in',
  nin: '_nin',
  like: '_like',
  nlike: '_nlike',
};
const CHOICE_OF = new Map(Object.entries(OPERATOR_OF).map(([choice, operator]) => [operator, choice as Choice]));
const NULL_TEST = '_is_null';
const LIST_CHOICES: Choice[] = ['in', 'nin'];
const NO_VALUE: Choice[] = ['empty', 'filled'];
const USER_CHOICES: Choice[] = ['eq', 'neq'];
const NUMBER = /^-?\d+(\.\d+)?$/;
const ENGINE_VARIABLE = /^x-excalibase-/i;

let counter = 0;
const nextId = (): string => `item-${++counter}`;

export const emptyGroup = (mode: 'and' | 'or' = 'and'): Group => ({ kind: 'group', id: nextId(), mode, items: [] });
export const newTest = (column = ''): Test => ({ kind: 'test', id: nextId(), column, choice: 'eq', value: '', user: false });

/** The choices a column's operators give, in the order a person reads them; the null test is two choices. */
export function choicesFor(operators: string[]): Choice[] {
  const named = [...CHOICE_OF].filter(([operator]) => operators.includes(operator)).map(([, choice]) => choice);
  return operators.includes(NULL_TEST) ? [...named, 'empty', 'filled'] : named;
}

const isUserVariable = (text: string): boolean => text.toLowerCase() === USER_VARIABLE.toLowerCase();

function scalar(input: Input, column: string, text: string): { value: unknown } | { problem: string } {
  const trimmed = text.trim();
  if (trimmed === '') {
    return { problem: `${column}: enter a value.` };
  }
  if (input === 'number') {
    if (!NUMBER.test(trimmed)) {
      return { problem: `${column}: enter a number.` };
    }
    const parsed = Number(trimmed);
    return { value: Number.isSafeInteger(parsed) || trimmed.includes('.') ? parsed : trimmed };
  }
  if (input === 'boolean') {
    return trimmed === 'true' || trimmed === 'false' ? { value: trimmed === 'true' } : { problem: `${column}: enter true or false.` };
  }
  return { value: text };
}

function listOf(input: Input, column: string, text: string): { value: unknown[] } | { problem: string } {
  const parts = text.split(',').map((part) => part.trim()).filter((part) => part !== '');
  if (parts.length === 0) {
    return { problem: `${column}: enter at least one value.` };
  }
  const values: unknown[] = [];
  for (const part of parts) {
    const read = scalar(input, column, part);
    if ('problem' in read) {
      return read;
    }
    values.push(read.value);
  }
  return { value: values };
}

function operandOf(test: Test, info: ColumnInfo): { value: unknown } | { problem: string } {
  if (test.user) {
    return USER_CHOICES.includes(test.choice)
      ? { value: USER_VARIABLE }
      : { problem: `${test.column}: the signed-in user can only be compared with "is" or "is not".` };
  }
  return LIST_CHOICES.includes(test.choice) ? listOf(info.input, test.column, test.value) : scalar(info.input, test.column, test.value);
}

function buildTest(test: Test, columns: ColumnInfo[]): { rule: Record<string, unknown> } | { problem: string } {
  if (test.column === '') {
    return { problem: 'Pick a column for every test.' };
  }
  const info = columns.find((column) => column.name === test.column);
  if (!info) {
    return { problem: `${test.column} is not a column of this table.` };
  }
  if (!choicesFor(info.operators).includes(test.choice)) {
    return { problem: `${test.column} cannot be tested with "${CHOICE_TEXT[test.choice]}".` };
  }
  if (NO_VALUE.includes(test.choice)) {
    return { rule: { [test.column]: { [NULL_TEST]: test.choice === 'empty' } } };
  }
  const operand = operandOf(test, info);
  if ('problem' in operand) {
    return operand;
  }
  return { rule: { [test.column]: { [OPERATOR_OF[test.choice as keyof typeof OPERATOR_OF]]: operand.value } } };
}

function buildGroup(group: Group, columns: ColumnInfo[], top: boolean, problems: string[]): Record<string, unknown> {
  if (group.items.length === 0) {
    if (!top) {
      problems.push('A group has no tests. Add one or remove the group.');
    }
    return {};
  }
  const parts = group.items.map((item) => {
    if (item.kind === 'group') {
      return buildGroup(item, columns, false, problems);
    }
    const built = buildTest(item, columns);
    if ('problem' in built) {
      problems.push(built.problem);
      return {};
    }
    return built.rule;
  });
  const [only] = parts;
  return parts.length === 1 && only !== undefined ? only : { [group.mode === 'and' ? '_and' : '_or']: parts };
}

/** The rule the group says, or every problem found in it, each named once. */
export function toRule(group: Group, columns: ColumnInfo[]): Built {
  const problems: string[] = [];
  const rule = buildGroup(group, columns, true, problems);
  const unique = [...new Set(problems)];
  return unique.length > 0 ? { ok: false, problems: unique } : { ok: true, rule };
}

const isObject = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value);

function valueText(value: unknown): string | null {
  if (typeof value === 'string') {
    return ENGINE_VARIABLE.test(value) ? null : value;
  }
  return typeof value === 'number' || typeof value === 'boolean' ? String(value) : null;
}

function readOperator(column: string, operator: string, operand: unknown): Test | null {
  const base = newTest(column);
  if (operator === NULL_TEST) {
    return typeof operand === 'boolean' ? { ...base, choice: operand ? 'empty' : 'filled' } : null;
  }
  const choice = CHOICE_OF.get(operator);
  if (choice === undefined) {
    return null;
  }
  if (Array.isArray(operand)) {
    const texts = operand.map(valueText);
    return LIST_CHOICES.includes(choice) && texts.every((text) => text !== null) ? { ...base, choice, value: texts.join(', ') } : null;
  }
  if (typeof operand === 'string' && isUserVariable(operand)) {
    return USER_CHOICES.includes(choice) ? { ...base, choice, user: true } : null;
  }
  const text = valueText(operand);
  return text === null || LIST_CHOICES.includes(choice) ? null : { ...base, choice, value: text };
}

function readColumn(column: string, operators: unknown): Test[] | null {
  if (!isObject(operators) || Object.keys(operators).length === 0) {
    return null;
  }
  const tests = Object.entries(operators).map(([operator, operand]) => readOperator(column, operator, operand));
  return tests.every((test) => test !== null) ? (tests as Test[]) : null;
}

function readKey(key: string, value: unknown): Item | Item[] | null {
  if (key === '_and' || key === '_or') {
    return readList(key, value);
  }
  return key.startsWith('_') || ENGINE_VARIABLE.test(key) ? null : readColumn(key, value);
}

function readKeys(rule: Record<string, unknown>): Item[] | null {
  const items: Item[] = [];
  for (const [key, value] of Object.entries(rule)) {
    const read = readKey(key, value);
    if (read === null) {
      return null;
    }
    items.push(...(Array.isArray(read) ? read : [read]));
  }
  return items;
}

function readList(key: '_and' | '_or', list: unknown): Group | null {
  if (!Array.isArray(list)) {
    return null;
  }
  const items: Item[] = [];
  for (const element of list) {
    const group = fromRule(element);
    if (group === null) {
      return null;
    }
    const [only] = group.items;
    items.push(group.items.length === 1 && group.mode === 'and' && only !== undefined ? only : group);
  }
  return { ...emptyGroup(key === '_and' ? 'and' : 'or'), items };
}

/** The group a rule is, or null when it uses something the builder does not show (a relationship, _not, _exists, a variable). */
export function fromRule(rule: unknown): Group | null {
  if (!isObject(rule)) {
    return null;
  }
  const keys = Object.keys(rule);
  if ((keys.includes('_and') || keys.includes('_or')) && keys.length > 1) {
    return null;
  }
  if (keys.length === 1 && (keys[0] === '_and' || keys[0] === '_or')) {
    return readList(keys[0], rule[keys[0]]);
  }
  const items = readKeys(rule);
  return items === null ? null : { ...emptyGroup('and'), items };
}

function say(test: Test): string {
  if (NO_VALUE.includes(test.choice)) {
    return `${test.column} ${CHOICE_TEXT[test.choice]}`;
  }
  return `${test.column} ${CHOICE_TEXT[test.choice]} ${test.user ? 'the signed-in user' : test.value}`;
}

/** The rule in words: "owner_id is the signed-in user and (status is one of open, new or done is empty)". */
export function sentence(group: Group): string {
  if (group.items.length === 0) {
    return 'every row';
  }
  const joiner = ` ${group.mode === 'and' ? 'and' : 'or'} `;
  return group.items.map((item) => (item.kind === 'group' ? `(${sentence(item)})` : say(item))).join(joiner);
}

/** The line a permissions text holds for this part of a rule. */
export const ruleLine = (part: 'filter' | 'check', rule: Record<string, unknown>): string => `${part}: ${JSON.stringify(rule)}`;

/** The tree with the item of the given id changed, or removed when `change` gives null. The tree passed in is never touched. */
export function changeItem(group: Group, id: string, change: (item: Item) => Item | null): Group {
  const items: Item[] = [];
  for (const item of group.items) {
    const changed = item.id === id ? change(item) : item;
    if (changed !== null) {
      items.push(changed.kind === 'group' ? changeItem(changed, id, change) : changed);
    }
  }
  return { ...group, items };
}

/** The tree with `item` added at the end of the group of the given id. */
export function addTo(group: Group, id: string, item: Item): Group {
  const items = group.items.map((held) => (held.kind === 'group' ? addTo(held, id, item) : held));
  return { ...group, items: group.id === id ? [...items, item] : items };
}

/** The tree with the group of the given id (the top one included) set to need all of its tests or any one. */
export function setMode(tree: Group, id: string, mode: Group['mode']): Group {
  if (tree.id === id) {
    return { ...tree, mode };
  }
  return changeItem(tree, id, (item) => (item.kind === 'group' ? { ...item, mode } : item));
}

function sameTree(left: unknown, right: unknown): boolean {
  if (Array.isArray(left) || Array.isArray(right)) {
    return Array.isArray(left) && Array.isArray(right) && left.length === right.length && left.every((item, index) => sameTree(item, right[index]));
  }
  if (isObject(left) && isObject(right)) {
    const keys = Object.keys(left);
    return keys.length === Object.keys(right).length && keys.every((key) => key in right && sameTree(left[key], right[key]));
  }
  return Object.is(left, right);
}

/**
 * The group a rule is, only when writing that group back gives exactly the same rule: a list value holding a comma, a
 * number the column takes as text, two operators on one column and the like are not shown, so they are never rewritten.
 */
export function readRule(rule: unknown, columns: ColumnInfo[]): Group | null {
  const group = fromRule(rule);
  if (group === null) {
    return null;
  }
  const written = toRule(group, columns);
  return written.ok && sameTree(written.rule, rule) ? group : null;
}
