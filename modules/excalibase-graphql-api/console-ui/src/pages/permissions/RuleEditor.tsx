import { useMemo, useState } from 'react';
import type { SchemaTable } from '../../api';
import { conditionOf, ruleText, writableProblem, type Operation, type PermissionsDoc, type RulePart } from '../../lib/docmodel';
import { hiddenColumns } from '../../lib/roles';
import { sentence, toRule, type ColumnInfo, type Group } from '../../lib/ruleBuilder';
import { keyOf } from '../../schema';
import { useWorkbench } from '../../workbench';
import { GroupEditor } from './GroupEditor';
import { RuleTest } from './RuleTest';

const GIVES: Record<Operation, string> = { select: 'read', insert: 'add rows to', update: 'change rows in', delete: 'remove rows from' };

interface Props {
  doc: PermissionsDoc;
  table: SchemaTable;
  role: string;
  operation: Operation;
  part: RulePart;
  projectId: string;
  initial: Group;
}

export const columnsOf = (table: SchemaTable): ColumnInfo[] =>
  table.columns.map((column) => ({ name: column.name, operators: column.ruleOperators ?? [], input: column.ruleInput ?? 'text' }));

/** The builder for one rule: its tests, what they say in words and in the file, the draft it applies to, and the test as a role. */
export function RuleEditor({ doc, table, role, operation, part, projectId, initial }: Props) {
  const workbench = useWorkbench();
  const [group, setGroup] = useState<Group>(initial);
  const [problem, setProblem] = useState<string | null>(null);
  const [done, setDone] = useState(false);
  const columns = useMemo(() => columnsOf(table), [table]);
  const key = keyOf(table);
  const built = toRule(group, columns);
  const held = conditionOf(doc, key, role, operation, part);
  const unwritable = built.ok ? writableProblem(doc, built.rule) : null;
  const problems = built.ok ? (unwritable === null ? [] : [unwritable]) : built.problems;
  const ready = built.ok && unwritable === null;
  const applied = built.ok && held !== undefined && JSON.stringify(held) === JSON.stringify(built.rule);
  const readable = readableColumns(doc, key, role, columns);

  function change(next: (tree: Group) => Group) {
    setGroup(next);
    setDone(false);
    setProblem(null);
  }

  function apply() {
    if (!built.ok || unwritable !== null) {
      return;
    }
    const accepted = workbench.setRule(key, role, operation, part, built.rule);
    setDone(accepted);
    setProblem(accepted ? null : 'The draft is being read or saved just now. Try again in a moment.');
  }

  return (
    <>
      <GroupEditor group={group} columns={columns} label="The rule needs" onChange={change} flat={table.document === true} />
      {problems.length === 0 ? null : (
        <div role="alert" className="notice bad">
          {problems.map((text) => (
            <p key={text}>{text}</p>
          ))}
        </div>
      )}
      <section className="card" aria-label="Preview of the rule">
        <h2>What it says</h2>
        <p>
          Matches: <strong>{sentence(group)}</strong>
        </p>
        <pre className="mono" aria-label="The rule as the file holds it">
          {ready ? ruleText(doc, operation, part, built.rule) : 'Fix the problems above to see the rule.'}
        </pre>
        {held === undefined && ready ? (
          <p className="notice warn">
            Applying this also lets {role} {GIVES[operation]} {table.name}.
          </p>
        ) : null}
        <div className="actions">
          <button type="button" className="btn primary" disabled={!ready || applied} onClick={apply}>
            Apply to the draft
          </button>
          {done ? <span role="status">Applied. Save and apply from the top of the page to put it live.</span> : null}
        </div>
        {problem ? (
          <p role="status" className="hint">
            {problem}
          </p>
        ) : null}
      </section>
      {projectId === '' ? (
        <p className="hint">The engine names no project, so the console cannot run a test as a role here.</p>
      ) : operation === 'select' && part === 'filter' ? (
        <RuleTest projectId={projectId} table={table} role={role} columns={readable} draft={workbench.draft} applied={applied} />
      ) : (
        <p className="hint">Testing reads rows, so it runs for the read rule only.</p>
      )}
    </>
  );
}

function readableColumns(doc: PermissionsDoc, tableKey: string, role: string, columns: ColumnInfo[]): string[] {
  const all = columns.map((column) => column.name);
  const hidden = hiddenColumns(doc, tableKey, role, all);
  if (hidden === 'all') {
    return [];
  }
  return hidden === null ? all : all.filter((name) => !hidden.includes(name));
}
