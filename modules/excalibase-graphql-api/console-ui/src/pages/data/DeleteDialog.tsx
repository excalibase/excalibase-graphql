import type { SchemaTable } from '../../api';
import { Dialog } from '../../components/ui';
import { rowName } from './RowGrid';

interface Props {
  table: SchemaTable;
  row: Record<string, unknown>;
  problem: string | null;
  busy: boolean;
  onClose: () => void;
  onDelete: () => void;
}

export function DeleteDialog({ table, row, problem, busy, onClose, onDelete }: Props) {
  return (
    <Dialog title={`Delete row ${rowName(table, row)}?`} onClose={onClose}>
      <p>This removes the row from {table.name}. It cannot be undone.</p>
      {problem ? (
        <p role="alert" className="notice bad">
          {problem}
        </p>
      ) : null}
      <div className="actions">
        <button type="button" className="btn" data-autofocus onClick={onClose}>
          Cancel
        </button>
        <button type="button" className="btn danger" disabled={busy} onClick={onDelete}>
          Delete this row
        </button>
      </div>
    </Dialog>
  );
}
