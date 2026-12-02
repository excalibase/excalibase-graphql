// The per-table permissions screen's model: five ready-made rule sets, the columns a rule opens, and a rule in plain words.
// Everything is a pure edit of the permissions document; the engine still decides what is valid.
import { ruleOf, setColumns, setOperations, writableProblem, type Operation, type PermissionsDoc } from './docmodel';
import { readRule, sentence, USER_VARIABLE, type ColumnInfo } from './ruleBuilder';

export type TemplateId = 'everyone-reads' | 'own-rows' | 'read-all-change-own' | 'full-access' | 'no-access';

export interface Template {
  id: TemplateId;
  title: string;
  description: string;
  /** The template limits rows to the signed-in user, so it needs the column that holds the owner. */
  needsOwner: boolean;
}

export const TEMPLATES: readonly Template[] = [
  { id: 'everyone-reads', title: 'Everyone reads, nobody writes', description: 'Read every row and column. No adding, changing or removing.', needsOwner: false },
  { id: 'own-rows', title: 'Own rows only', description: 'Read, add, change and remove only the rows the signed-in user owns.', needsOwner: true },
  { id: 'read-all-change-own', title: 'Read all, change own', description: 'Read every row. Add, change and remove only the rows the user owns.', needsOwner: true },
  { id: 'full-access', title: 'Full access', description: 'Read, add, change and remove every row and column.', needsOwner: false },
  { id: 'no-access', title: 'No access', description: 'Take every permission on this table away from the role.', needsOwner: false },
];

export type Edit = { ok: true; doc: PermissionsDoc } | { ok: false; problem: string };

const NEEDS_OWNER = 'Pick the column that holds the owner of each row.';
const OWNER_NAME = /^(user|owner|created_by|author|account|customer)(_id)?$/;
const ANY = '*';

const everyRow = { filter: {}, columns: ANY };

// Each use gets its own copy: one object in two places is written to YAML as an anchor and an alias, which the engine refuses.
const ownWrites = (own: () => Record<string, unknown>): Partial<Record<Operation, unknown>> => ({
  insert: { check: own(), columns: ANY },
  update: { filter: own(), check: own(), columns: ANY },
  delete: { filter: own() },
});

function operationsFor(id: TemplateId, own: () => Record<string, unknown>): Partial<Record<Operation, unknown>> {
  switch (id) {
    case 'everyone-reads':
      return { select: everyRow };
    case 'full-access':
      return { select: everyRow, insert: { check: {}, columns: ANY }, update: { filter: {}, check: {}, columns: ANY }, delete: { filter: {} } };
    case 'no-access':
      return {};
    case 'own-rows':
      return { select: { filter: own(), columns: ANY }, ...ownWrites(own) };
    default:
      return { select: everyRow, ...ownWrites(own) };
  }
}

/** The document with the role's rule on the table replaced by the template's; other roles and tables are untouched. */
export function applyTemplate(doc: PermissionsDoc, table: string, role: string, id: TemplateId, ownerColumn: string): Edit {
  const template = TEMPLATES.find((entry) => entry.id === id);
  if (!template) {
    return { ok: false, problem: 'That template does not exist.' };
  }
  if (template.needsOwner && ownerColumn === '') {
    return { ok: false, problem: NEEDS_OWNER };
  }
  const own = () => ({ [ownerColumn]: { _eq: USER_VARIABLE } });
  const problem = template.needsOwner ? writableProblem(doc, own()) : null;
  return problem === null ? { ok: true, doc: setOperations(doc, table, role, operationsFor(id, own)) } : { ok: false, problem };
}

/** The column whose name says it holds the owner, or empty when none does. It only pre-fills the choice; the person confirms it. */
export function ownerColumnGuess(columns: ColumnInfo[]): string {
  return columns.find((column) => column.operators.includes('_eq') && OWNER_NAME.test(column.name))?.name ?? '';
}

/** The names of the columns an operation opens, in the order of the table; `*` and an unstated list open every column. */
export function columnChoice(operation: Record<string, unknown> | undefined, all: string[]): string[] {
  const held = operation?.columns;
  if (!Array.isArray(held)) {
    return all;
  }
  const chosen = new Set(held.map(String));
  return all.filter((name) => chosen.has(name));
}

/** True when the operation opens every column by `*`, which also covers columns added later. */
export const opensAllColumns = (operation: Record<string, unknown> | undefined): boolean => !Array.isArray(operation?.columns);

/**
 * The document with the columns of one operation set, in table order. A rule that held `*` or no list keeps `*` when every
 * column is chosen; a rule that listed its columns keeps a list, so a column added later is never opened by an edit here.
 */
export function setColumnChoice(doc: PermissionsDoc, table: string, role: string, operation: Operation, chosen: string[], all: string[]): Edit {
  if (operation === 'delete') {
    return { ok: false, problem: 'Removing rows has no columns to choose.' };
  }
  const picked = all.filter((name) => chosen.includes(name));
  if (picked.length === 0) {
    return { ok: false, problem: 'Keep at least one column, or take the permission away.' };
  }
  const held = ruleOf(doc, table, role)?.[operation] as Record<string, unknown> | undefined;
  const everyColumn = picked.length === all.length && opensAllColumns(held);
  return { ok: true, doc: setColumns(doc, table, role, operation, everyColumn ? ANY : picked) };
}

const CUSTOM = 'the rows a custom rule picks (see Advanced)';

/** A row condition in words: every row, the builder's sentence, or a note that a hand-written rule is left alone. */
export function saysRows(condition: unknown, columns: ColumnInfo[]): string {
  const group = readRule(condition, columns);
  if (group === null) {
    return CUSTOM;
  }
  return group.items.length === 0 ? 'every row' : `rows where ${sentence(group)}`;
}
