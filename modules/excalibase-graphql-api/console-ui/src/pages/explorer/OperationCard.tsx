import { useId, useState } from 'react';
import { ApiError, runRest, type RestReply } from '../../api';
import { queryOf, restTarget, type Operation } from '../../lib/openapi';
import { useSession } from '../../session';
import { SERVICE } from '../data/ViewAsSelect';

interface Props {
  projectId: string;
  viewAs: string;
  userId: string;
  operation: Operation;
}

const UNREACHABLE = 'The engine could not be reached.';

/** The body is shown as the engine wrote it, indented when it is JSON. */
function pretty(reply: RestReply): string {
  try {
    return JSON.stringify(JSON.parse(reply.body), null, 2);
  } catch {
    return reply.body;
  }
}

/** One operation of the document with a try-it form. A write is not sent while viewing as a role; the engine refuses it too. */
export function OperationCard({ projectId, viewAs, userId, operation }: Props) {
  const id = useId();
  const { expired } = useSession();
  const [values, setValues] = useState<Record<string, string>>({});
  const [filters, setFilters] = useState('');
  const [body, setBody] = useState(operation.body ?? '');
  const [reply, setReply] = useState<RestReply | null>(null);
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const write = operation.method !== 'GET';
  const blocked = write && viewAs !== SERVICE;

  async function send() {
    setProblem(null);
    setReply(null);
    let target: string;
    try {
      target = restTarget(operation.path, queryOf(values, filters));
    } catch (failure) {
      setProblem(failure instanceof Error ? failure.message : 'That request cannot be sent.');
      return;
    }
    setBusy(true);
    try {
      setReply(await runRest(projectId, { method: operation.method, target, body: operation.body === null ? undefined : body }, viewAs || undefined, userId));
    } catch (failure) {
      if (failure instanceof ApiError && failure.status === 401) {
        expired();
        return;
      }
      setProblem(UNREACHABLE);
    } finally {
      setBusy(false);
    }
  }

  return (
    <li className="card operation">
      <h2>
        <span className="method">{operation.method}</span> <code>{operation.path}</code>
      </h2>
      {operation.summary ? <p>{operation.summary}</p> : null}
      <div className="form">
        {operation.parameters.map((parameter) => (
          <div className="field" key={parameter.name}>
            <label htmlFor={`${id}-${parameter.name}`}>{parameter.name}</label>
            <input
              id={`${id}-${parameter.name}`}
              className="input"
              autoComplete="off"
              spellCheck={false}
              placeholder={parameter.description}
              value={values[parameter.name] ?? ''}
              onChange={(event) => setValues({ ...values, [parameter.name]: event.target.value })}
            />
          </div>
        ))}
        <div className="field">
          <label htmlFor={`${id}-filters`}>Filters</label>
          <input id={`${id}-filters`} className="input" autoComplete="off" spellCheck={false} placeholder="owner=eq.ann&amount=gt.5" value={filters} onChange={(event) => setFilters(event.target.value)} />
        </div>
        {operation.body !== null ? (
          <div className="field">
            <label htmlFor={`${id}-body`}>Body</label>
            <textarea id={`${id}-body`} className="input mono" rows={6} spellCheck={false} value={body} onChange={(event) => setBody(event.target.value)} />
          </div>
        ) : null}
        {blocked ? <p className="hint">Viewing as {viewAs} is read only, so this is not sent. Switch to service to change data.</p> : null}
        <div className="actions">
          <button type="button" className="btn primary" disabled={blocked || busy} onClick={() => void send()}>
            Send
          </button>
        </div>
      </div>
      {problem ? (
        <p role="alert" className="notice bad">
          {problem}
        </p>
      ) : null}
      {reply ? (
        <div aria-label="Response">
          <p>
            <strong>{reply.status}</strong>
          </p>
          <pre className="codebox">{pretty(reply)}</pre>
        </div>
      ) : null}
    </li>
  );
}
