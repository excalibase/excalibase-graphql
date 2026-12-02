import { useState, type ReactNode } from 'react';
import type { SchemaTable } from '../../api';
import { Empty, Loading } from '../../components/ui';
import { conditionOf, READ_PART, RULE_PARTS, tableKeysOf, type Operation, type RulePart } from '../../lib/docmodel';
import { listRoles } from '../../lib/roles';
import { emptyGroup, readRule, type Group } from '../../lib/ruleBuilder';
import { hrefOf, navigate } from '../../router';
import { keyOf, useSchema } from '../../schema';
import { useWorkbench } from '../../workbench';
import { columnsOf, RuleEditor } from './RuleEditor';

export interface RuleTarget {
  table: string;
  role: string;
  operation: Operation;
  part: RulePart;
}

const PREFIX = 'rules';
const PAGE = 'permissions';

/** The arg of a rules route: `rules/<table>/<role>/<operation>/<part>`, each piece optional. */
export function targetOf(arg: string, defaults: { table: string; role: string }): RuleTarget {
  const [, table = '', role = '', operation = '', part = ''] = arg.split('/');
  const found = RULE_PARTS.find((entry) => entry.operation === operation && entry.part === part) ?? READ_PART;
  return { table: table || defaults.table, role: role || defaults.role, operation: found.operation, part: found.part };
}

export const argOf = (target: RuleTarget): string => `${PREFIX}/${target.table}/${target.role}/${target.operation}/${target.part}`;
export const rulesHref = (target: RuleTarget): string => hrefOf(PAGE, argOf(target));
const partValue = (entry: { operation: Operation; part: RulePart }): string => `${entry.operation}.${entry.part}`;

export function Picker({ id, label, value, children, onChange }: { id: string; label: string; value: string; children: ReactNode; onChange: (value: string) => void }) {
  return (
    <div className="field">
      <label htmlFor={id}>{label}</label>
      <select id={id} className="select" value={value} onChange={(event) => onChange(event.target.value)}>
        {children}
      </select>
    </div>
  );
}

/** Row rules: pick a table, a role and which rule, and build it from tests instead of writing it. */
export function RulesView({ arg }: { arg: string }) {
  const workbench = useWorkbench();
  const schema = useSchema();
  const [started, setStarted] = useState<string | null>(null);
  const doc = workbench.tree;
  const tables = schema.data?.tables ?? [];
  if (!doc || (schema.status === 'loading' && tables.length === 0)) {
    return <Loading label="Reading the permissions" />;
  }
  const keys = tableKeysOf(tables, doc);
  const listed = listRoles(doc, workbench.addedRoles);
  const target = targetOf(arg, { table: keys[0] ?? '', role: listed[0] ?? 'user' });
  const roles = listed.includes(target.role) ? listed : [...listed, target.role];
  const table = tables.find((entry) => keyOf(entry) === target.table);
  const go = (next: Partial<RuleTarget>) => navigate(PAGE, argOf({ ...target, ...next }));
  const projectId = workbench.meta?.projectId || (typeof doc.projectId === 'string' ? doc.projectId : '');
  const condition = conditionOf(doc, target.table, target.role, target.operation, target.part);
  const read = condition === undefined ? emptyGroup('and') : readRule(condition, table ? columnsOf(table) : []);
  const identity = `${argOf(target)}|${JSON.stringify(condition ?? null)}`;
  return (
    <section aria-label="Row rules" className="content">
      <div>
        <h1>Row rules</h1>
        <p className="muted">Say which rows a role may see or change, with tests such as “owner is the signed-in user”. You do not have to write the rule.</p>
      </div>
      <div className="row">
        <Picker id="rule-table" label="Table" value={target.table} onChange={(value) => go({ table: value })}>
          {keys.map((key) => (
            <option key={key} value={key}>
              {key.startsWith('public.') ? key.slice('public.'.length) : key}
            </option>
          ))}
        </Picker>
        <Picker id="rule-role" label="Role" value={target.role} onChange={(value) => go({ role: value })}>
          {roles.map((role) => (
            <option key={role} value={role}>
              {role}
            </option>
          ))}
        </Picker>
        <Picker
          id="rule-part"
          label="Rule for"
          value={partValue(target)}
          onChange={(value) => go({ operation: value.split('.')[0] as Operation, part: value.split('.')[1] as RulePart })}
        >
          {RULE_PARTS.map((entry) => (
            <option key={partValue(entry)} value={partValue(entry)}>
              {entry.label}
            </option>
          ))}
        </Picker>
      </div>
      <Body table={table} read={read} started={started === identity} onStart={() => setStarted(identity)} identity={identity} target={target} projectId={projectId} />
    </section>
  );
}

interface BodyProps {
  table: SchemaTable | undefined;
  read: Group | null;
  started: boolean;
  onStart: () => void;
  identity: string;
  target: RuleTarget;
  projectId: string;
}

function Body({ table, read, started, onStart, identity, target, projectId }: BodyProps) {
  const workbench = useWorkbench();
  const doc = workbench.tree;
  if (!table || !doc) {
    return (
      <Empty title="That table is not here">
        <p>Pick one of the tables above.</p>
      </Empty>
    );
  }
  if (table.columns.every((column) => column.ruleOperators === undefined)) {
    return <p className="notice warn">The engine cannot tell which comparisons a row rule may make on this database, so the builder is not offered. Edit the rule in the YAML view.</p>;
  }
  if (read === null && !started) {
    return (
      <div role="status" className="notice info">
        <p>This rule uses something the builder does not show (a relationship, “not”, “exists” or a session variable) or would change when written back (a list value with a comma, a number in a text column, two comparisons on one column), so it is left exactly as it is.</p>
        <div className="actions">
          <a className="btn" href={hrefOf(PAGE, 'yaml')}>
            Open the YAML view
          </a>
          <button type="button" className="btn" onClick={onStart}>
            Start a new rule
          </button>
        </div>
      </div>
    );
  }
  return (
    <RuleEditor key={identity} doc={doc} table={table} role={target.role} operation={target.operation} part={target.part} projectId={projectId} initial={read ?? emptyGroup('and')} />
  );
}
