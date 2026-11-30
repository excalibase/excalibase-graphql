import type { SchemaTable } from '../../api';

interface Props {
  table: SchemaTable;
  columns: string[];
  rows: Array<Record<string, unknown>>;
  /** Null when the viewer may not change rows: no buttons are drawn at all. */
  onEdit: ((row: Record<string, unknown>) => void) | null;
  onDelete: ((row: Record<string, unknown>) => void) | null;
}

const show = (value: unknown): string => {
  if (value === null || value === undefined) {
    return 'null';
  }
  return typeof value === 'object' ? JSON.stringify(value) : String(value);
};

/** What names a row to a person: its primary key values. */
export const rowName = (table: SchemaTable, row: Record<string, unknown>): string =>
  table.columns
    .filter((column) => column.primaryKey)
    .map((column) => show(row[column.name]))
    .join(', ');

export function RowGrid({ table, columns, rows, onEdit, onDelete }: Props) {
  return (
    <div className="scroll">
      <table className="tbl" aria-label={`Rows of ${table.name}`}>
        <thead>
          <tr>
            {columns.map((column) => (
              <th key={column} scope="col">
                {column}
              </th>
            ))}
            {onEdit || onDelete ? <th scope="col">Change</th> : null}
          </tr>
        </thead>
        <tbody>
          {rows.map((row, index) => (
            <tr key={rowName(table, row) || index}>
              {columns.map((column) => (
                <td key={column} className={row[column] === null ? 'muted mono' : 'mono'}>
                  {show(row[column])}
                </td>
              ))}
              {onEdit || onDelete ? (
                <td>
                  <div className="actions">
                    {onEdit ? (
                      <button type="button" className="btn" aria-label={`Edit row ${rowName(table, row)}`} onClick={() => onEdit(row)}>
                        Edit
                      </button>
                    ) : null}
                    {onDelete ? (
                      <button type="button" className="btn danger" aria-label={`Delete row ${rowName(table, row)}`} onClick={() => onDelete(row)}>
                        Delete
                      </button>
                    ) : null}
                  </div>
                </td>
              ) : null}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
