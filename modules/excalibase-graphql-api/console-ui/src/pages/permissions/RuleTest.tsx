import { useState } from 'react';
import { ApiError, runData, type GraphqlReply, type SchemaTable } from '../../api';
import { dataErrorText } from '../../lib/dataErrors';
import { describe, UNREACHABLE } from '../../lib/outcome';
import { fieldName, selectQuery } from '../../lib/dataQuery';
import { useSession } from '../../session';
import { RowGrid } from '../data/RowGrid';

const LIMIT = 25;
const MAX_COLUMNS = 8;

interface Props {
  projectId: string;
  table: SchemaTable;
  role: string;
  /** The columns the role may read in the draft; empty when it can read none. */
  columns: string[];
  /** The draft text: the engine reads it, so what is tested is what a save would apply. */
  draft: string;
  /** Whether the rule on screen is the one the draft holds. */
  applied: boolean;
}

type Outcome = { kind: 'rows'; rows: Array<Record<string, unknown>> } | { kind: 'refused'; text: string };

function rowsText(count: number, role: string): string {
  if (count === 0) {
    return `No rows came back for ${role}.`;
  }
  const noun = count === 1 ? 'row' : 'rows';
  return `${count} ${noun} came back for ${role}.`;
}

/** Runs the draft as a role on the server and shows the rows that role would get: nothing is saved or changed. */
export function RuleTest({ projectId, table, role, columns, draft, applied }: Props) {
  const { expired } = useSession();
  const [userId, setUserId] = useState('');
  const [busy, setBusy] = useState(false);
  const [outcome, setOutcome] = useState<Outcome | null>(null);
  const shown = columns.slice(0, MAX_COLUMNS);

  async function run() {
    setBusy(true);
    try {
      const reply: GraphqlReply = await runData(projectId, selectQuery(table, shown, [], { limit: LIMIT, offset: 0 }), role, {}, { rules: draft, userId: userId.trim() });
      setOutcome(
        reply.errors?.length
          ? { kind: 'refused', text: dataErrorText(reply.errors) }
          : { kind: 'rows', rows: (reply.data?.[fieldName(table)] as Array<Record<string, unknown>> | undefined) ?? [] },
      );
    } catch (failure) {
      if (failure instanceof ApiError && failure.status === 401) {
        expired();
        return;
      }
      setOutcome({ kind: 'refused', text: failure instanceof ApiError ? describe(failure) : UNREACHABLE });
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="card" aria-label="Test as the role">
      <h2>Test as {role}</h2>
      <p className="muted">See the rows {role} would get, read from your database as that role, with the rules in your draft. Nothing is saved or changed.</p>
      <div className="row">
        <div className="field">
          <label htmlFor="test-user">Test with this user id</label>
          <input id="test-user" className="input" value={userId} maxLength={128} placeholder="the id the signed-in user would have" onChange={(event) => setUserId(event.target.value)} />
        </div>
        <button type="button" className="btn primary" disabled={busy || !applied || shown.length === 0} onClick={() => void run()}>
          {busy ? 'Testing…' : `Test as ${role}`}
        </button>
      </div>
      {applied ? null : <p className="hint">Apply the rule to the draft first: the test runs the draft.</p>}
      {applied && shown.length === 0 ? <p className="hint">{role} cannot read any column of this table in the draft, so there is nothing to show.</p> : null}
      {outcome?.kind === 'refused' ? (
        <p role="alert" className="notice bad">
          {outcome.text}
        </p>
      ) : null}
      {outcome?.kind === 'rows' ? (
        <>
          <p role="status">{rowsText(outcome.rows.length, role)}</p>
          {outcome.rows.length > 0 ? <RowGrid table={table} columns={shown} rows={outcome.rows} onEdit={null} onDelete={null} /> : null}
          {outcome.rows.length === LIMIT ? <p className="hint">Only the first {LIMIT} rows are shown.</p> : null}
        </>
      ) : null}
    </section>
  );
}
