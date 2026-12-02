import { useState } from 'react';
import type { SchemaTable } from '../../api';
import { Empty, Loading } from '../../components/ui';
import { OPERATIONS, ruleOf, tableKeysOf, type Operation, type PermissionsDoc } from '../../lib/docmodel';
import { listRoles } from '../../lib/roles';
import type { ColumnInfo } from '../../lib/ruleBuilder';
import { applyTemplate, columnChoice, opensAllColumns, ownerColumnGuess, saysRows, setColumnChoice, TEMPLATES, type TemplateId } from '../../lib/tableAccess';
import { navigate } from '../../router';
import { keyOf, useSchema } from '../../schema';
import { useWorkbench } from '../../workbench';
import { columnsOf } from './RuleEditor';
import { Picker } from './RulesView';

const PAGE = 'permissions';
const PREFIX = 'table';
const VERB: Record<Operation, string> = { select: 'read', insert: 'add', update: 'change', delete: 'remove' };
const TITLE: Record<Operation, string> = { select: 'Read', insert: 'Add', update: 'Change', delete: 'Remove' };
const HAS_COLUMNS: Operation[] = ['select', 'insert', 'update'];

/** The arg of a table route: `table/<table>/<role>`, each piece optional. */
export function tableTargetOf(arg: string, defaults: { table: string; role: string }): { table: string; role: string } {
  const [, table = '', role = ''] = arg.split('/');
  return { table: table || defaults.table, role: role || defaults.role };
}

const shown = (key: string): string => (key.startsWith('public.') ? key.slice('public.'.length) : key);

type Held = { filter?: unknown; check?: unknown; columns?: unknown } | undefined;

function conditionOfOperation(operation: Operation, held: Held): unknown {
  return operation === 'insert' ? held?.check : held?.filter;
}

function sentenceOf(role: string, operation: Operation, held: Held, columns: ColumnInfo[]): string {
  if (held === undefined) {
    return `${role} cannot ${VERB[operation]} rows`;
  }
  return `${role} can ${VERB[operation]} ${saysRows(conditionOfOperation(operation, held) ?? {}, columns)}`;
}

interface ActionProps {
  operation: Operation;
  role: string;
  tableKey: string;
  doc: PermissionsDoc;
  columns: ColumnInfo[];
  writable: boolean;
  onProblem: (problem: string | null) => void;
}

function ActionCard({ operation, role, tableKey, doc, columns, writable, onProblem }: ActionProps) {
  const workbench = useWorkbench();
  const held = ruleOf(doc, tableKey, role)?.[operation] as Held;
  const all = columns.map((column) => column.name);
  const chosen = columnChoice(held, all);
  const legend = opensAllColumns(held) && chosen.length === all.length ? 'all, including columns added later' : chosen.join(', ');

  function toggle(name: string) {
    const next = chosen.includes(name) ? chosen.filter((entry) => entry !== name) : [...chosen, name];
    onProblem(workbench.applyEdit((current) => setColumnChoice(current, tableKey, role, operation, next, all)));
  }

  return (
    <section className="card" aria-label={TITLE[operation]}>
      <h2>{TITLE[operation]}</h2>
      <p>{sentenceOf(role, operation, held, columns)}</p>
      {held !== undefined && HAS_COLUMNS.includes(operation) ? (
        <fieldset className="columns">
          <legend className="hint">{`Columns: ${legend}`}</legend>
          {all.map((name) => (
            <label key={name} className="check">
              <input type="checkbox" checked={chosen.includes(name)} disabled={!writable} onChange={() => toggle(name)} />
              {name}
            </label>
          ))}
        </fieldset>
      ) : null}
    </section>
  );
}

interface TemplatesProps {
  role: string;
  tableKey: string;
  columns: ColumnInfo[];
  writable: boolean;
  onProblem: (problem: string | null) => void;
}

function Templates({ role, tableKey, columns, writable, onProblem }: TemplatesProps) {
  const workbench = useWorkbench();
  const owners = columns.filter((column) => column.operators.includes('_eq'));
  const [chosenOwner, setOwner] = useState<string | null>(null);
  const picked = chosenOwner === '' || owners.some((column) => column.name === chosenOwner);
  const owner = chosenOwner !== null && picked ? chosenOwner : ownerColumnGuess(columns);
  const apply = (id: TemplateId) => onProblem(workbench.applyEdit((current) => applyTemplate(current, tableKey, role, id, owner)));
  return (
    <section className="card" aria-label="Templates">
      <h2>Start from a template</h2>
      <p className="muted">A template replaces what {role} can do with {shown(tableKey)}. Nothing goes live until you save.</p>
      <Picker id="owner-column" label="Owner column" value={owner} onChange={setOwner}>
        <option value="">Choose a column</option>
        {owners.map((column) => (
          <option key={column.name} value={column.name}>
            {column.name}
          </option>
        ))}
      </Picker>
      <ul className="templates">
        {TEMPLATES.map((template) => (
          <li key={template.id}>
            <strong>{template.title}</strong>
            <span className="muted">{template.description}</span>
            <button type="button" className="btn" disabled={!writable} onClick={() => apply(template.id)}>
              {`Use ${template.title}`}
            </button>
          </li>
        ))}
      </ul>
    </section>
  );
}

/** One table, one role: what each action allows in plain words, the columns it opens, and five ready-made starting points. */
export function TableView({ arg }: { arg: string }) {
  const workbench = useWorkbench();
  const schema = useSchema();
  const doc = workbench.tree;
  if (!doc || (schema.status === 'loading' && (schema.data?.tables ?? []).length === 0)) {
    return <Loading label="Reading the permissions" />;
  }
  return <TableBody arg={arg} doc={doc} tables={schema.data?.tables ?? []} />;
}

function TableBody({ arg, doc, tables }: { arg: string; doc: PermissionsDoc; tables: SchemaTable[] }) {
  const workbench = useWorkbench();
  const [shownProblem, setShownProblem] = useState<{ text: string; scope: string } | null>(null);
  const keys = tableKeysOf(tables, doc);
  const roles = listRoles(doc, workbench.addedRoles);
  // Fixed when the screen opens, so the table and role stay put when an edit empties what they were picked from.
  const [defaults] = useState(() => ({
    table: keys.find((key) => roles.some((role) => ruleOf(doc, key, role) !== null)) ?? keys[0] ?? '',
    role: roles[0] ?? 'user',
  }));
  const target = tableTargetOf(arg, defaults);
  const table = tables.find((entry) => keyOf(entry) === target.table);
  const listed = roles.includes(target.role) ? roles : [...roles, target.role];
  const scope = `${target.table}/${target.role}`;
  // An error belongs to the table and role it was raised on: leaving them drops it, so coming back does not show it again.
  if (shownProblem !== null && shownProblem.scope !== scope) {
    setShownProblem(null);
  }
  const problem = shownProblem?.scope === scope ? shownProblem.text : null;
  const onProblem = (text: string | null) => setShownProblem(text === null ? null : { text, scope });
  const go = (next: Partial<typeof target>) => navigate(PAGE, `${PREFIX}/${next.table ?? target.table}/${next.role ?? target.role}`);
  const writable = workbench.meta?.writable === true;
  return (
    <section aria-label="Table access" className="content">
      <div>
        <h1>{`Who can do what with ${shown(target.table)}`}</h1>
        <p className="muted">Row rules and columns only. Everything here is a change to the draft until you save and apply it.</p>
        {writable ? null : <p className="notice warn">Read-only source: nothing here can be saved.</p>}
      </div>
      <div className="row">
        <Picker id="table-pick" label="Table" value={target.table} onChange={(value) => go({ table: value })}>
          {keys.includes(target.table) ? null : <option value={target.table}>{shown(target.table)}</option>}
          {keys.map((key) => (
            <option key={key} value={key}>
              {shown(key)}
            </option>
          ))}
        </Picker>
        <Picker id="role-pick" label="Role" value={target.role} onChange={(value) => go({ role: value })}>
          {listed.map((role) => (
            <option key={role} value={role}>
              {role}
            </option>
          ))}
        </Picker>
      </div>
      {table ? (
        <TableActions key={scope} doc={doc} table={table} role={target.role} writable={writable} problem={problem} onProblem={onProblem} />
      ) : (
        <Empty title={`No table named ${shown(target.table)}`}>
          <p>The engine does not serve it. Pick another table above.</p>
        </Empty>
      )}
    </section>
  );
}

interface ActionsProps {
  doc: PermissionsDoc;
  table: SchemaTable;
  role: string;
  writable: boolean;
  problem: string | null;
  onProblem: (problem: string | null) => void;
}

function TableActions({ doc, table, role, writable, problem, onProblem }: ActionsProps) {
  const columns = columnsOf(table);
  const tableKey = keyOf(table);
  return (
    <>
      {problem ? (
        <div role="alert" className="notice bad">
          <p>{problem}</p>
        </div>
      ) : null}
      <Templates role={role} tableKey={tableKey} columns={columns} writable={writable} onProblem={onProblem} />
      {OPERATIONS.map((operation) => (
        <ActionCard key={operation} operation={operation} role={role} tableKey={tableKey} doc={doc} columns={columns} writable={writable} onProblem={onProblem} />
      ))}
    </>
  );
}
