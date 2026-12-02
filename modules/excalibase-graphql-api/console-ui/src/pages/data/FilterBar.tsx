import { useState, type FormEvent } from 'react';
import type { SchemaTable } from '../../api';
import { operatorsFor, type Filter, type Operator } from '../../lib/dataQuery';

interface Props {
  table: SchemaTable;
  applied: Filter | null;
  onApply: (filter: Filter | null) => void;
}

const NEEDS_NO_VALUE: ReadonlySet<Operator> = new Set(['isNull', 'isNotNull']);

export function FilterBar({ table, applied, onApply }: Props) {
  const [column, setColumn] = useState(table.columns[0]?.name ?? '');
  const [op, setOp] = useState<Operator>('eq');
  const [value, setValue] = useState('');

  const operators = operatorsFor(table, column);

  function pickColumn(name: string) {
    setColumn(name);
    if (!operatorsFor(table, name).includes(op)) {
      setOp('eq');
    }
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    onApply({ column, op, value });
  }

  return (
    <form className="actions" onSubmit={submit} aria-label="Filter rows">
      <select className="input" aria-label="Filter column" value={column} onChange={(event) => pickColumn(event.target.value)}>
        {table.columns.map((entry) => (
          <option key={entry.name} value={entry.name}>
            {entry.name}
          </option>
        ))}
      </select>
      <select className="input" aria-label="Filter operator" value={op} onChange={(event) => setOp(event.target.value as Operator)}>
        {operators.map((operator) => (
          <option key={operator} value={operator}>
            {operator}
          </option>
        ))}
      </select>
      {NEEDS_NO_VALUE.has(op) ? null : <input className="input" aria-label="Filter value" autoComplete="off" spellCheck={false} value={value} onChange={(event) => setValue(event.target.value)} />}
      <button type="submit" className="btn primary">
        Apply filter
      </button>
      {applied ? (
        <button type="button" className="btn" onClick={() => onApply(null)}>
          Clear filter
        </button>
      ) : null}
    </form>
  );
}
