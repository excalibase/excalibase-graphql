import { useState, type FormEvent } from 'react';
import type { SchemaTable } from '../../api';
import { Dialog } from '../../components/ui';

export type RowValues = Record<string, string | null>;

interface Props {
  table: SchemaTable;
  /** The row being edited, or null to add one. */
  row: Record<string, unknown> | null;
  problem: string | null;
  busy: boolean;
  onSave: (values: RowValues) => void;
  onClose: () => void;
}

const asText = (value: unknown): string => {
  if (value === null || value === undefined) {
    return '';
  }
  return typeof value === 'object' ? JSON.stringify(value) : String(value);
};

/** Adds a row (blank fields are left out) or edits one (only what changed is sent; the primary key stays fixed). */
export function RowDialog({ table, row, problem, busy, onSave, onClose }: Props) {
  const [texts, setTexts] = useState<Record<string, string>>(() => Object.fromEntries(table.columns.map((column) => [column.name, asText(row?.[column.name])])));
  const [nulled, setNulled] = useState<Record<string, boolean>>({});

  function submit(event: FormEvent) {
    event.preventDefault();
    const values: RowValues = {};
    for (const column of table.columns) {
      const name = column.name;
      const changed = row === null ? texts[name] !== '' : texts[name] !== asText(row[name]) || nulled[name];
      if (changed && !(row !== null && column.primaryKey)) {
        values[name] = nulled[name] ? null : (texts[name] ?? '');
      }
    }
    onSave(values);
  }

  return (
    <Dialog title={row === null ? `Add a row to ${table.name}` : `Edit a row of ${table.name}`} onClose={onClose}>
      <form className="form" onSubmit={submit}>
        {table.columns.map((column, index) => (
          <div className="field" key={column.name}>
            <label htmlFor={`row-${column.name}`}>{column.name}</label>
            <input
              id={`row-${column.name}`}
              className="input"
              autoComplete="off"
              spellCheck={false}
              data-autofocus={index === 0 ? true : undefined}
              disabled={(row !== null && column.primaryKey) || nulled[column.name]}
              value={texts[column.name] ?? ''}
              onChange={(event) => setTexts({ ...texts, [column.name]: event.target.value })}
            />
            <span className="hint">{column.type}</span>
            {row !== null && !column.primaryKey ? (
              <label className="hint">
                <input type="checkbox" checked={nulled[column.name] ?? false} onChange={(event) => setNulled({ ...nulled, [column.name]: event.target.checked })} /> Set {column.name} to null
              </label>
            ) : null}
          </div>
        ))}
        {problem ? (
          <p role="alert" className="notice bad">
            {problem}
          </p>
        ) : null}
        <div className="actions">
          <button type="button" className="btn" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="btn primary" disabled={busy}>
            Save row
          </button>
        </div>
      </form>
    </Dialog>
  );
}
