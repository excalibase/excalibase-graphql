import type { GraphqlReply, SchemaTable } from '../../api';
import { Empty, ErrorState, Loading } from '../../components/ui';
import { dataErrorText } from '../../lib/dataErrors';
import type { Request } from '../../session';
import { RowGrid } from './RowGrid';

const PAGE_SIZE = 25;

interface Props {
  table: SchemaTable;
  /** The columns the viewer may read; null when the role cannot read the table. */
  columns: string[] | null;
  viewAs: string;
  rows: Request<GraphqlReply | null>;
  list: Array<Record<string, unknown>>;
  offset: number;
  onPage: (offset: number) => void;
  onEdit: ((row: Record<string, unknown>) => void) | null;
  onDelete: ((row: Record<string, unknown>) => void) | null;
}

/** What sits under the filter: the unreadable, loading and failed states, or the rows with their paging. */
export function RowsArea({ table, columns, viewAs, rows, list, offset, onPage, onEdit, onDelete }: Props) {
  if (columns === null) {
    return (
      <Empty title="Nothing to show">
        <p>{viewAs} cannot read this table.</p>
      </Empty>
    );
  }
  if (rows.status === 'error') {
    return <ErrorState message={rows.error ?? 'The rows could not be read.'} onRetry={rows.reload} />;
  }
  if (!rows.data) {
    return <Loading label="Loading rows" />;
  }
  if (rows.data.errors?.length) {
    return <ErrorState message={dataErrorText(rows.data.errors)} onRetry={rows.reload} />;
  }
  return (
    <>
      <RowGrid table={table} columns={columns} rows={list} onEdit={onEdit} onDelete={onDelete} />
      {list.length === 0 ? <p className="hint">No rows here.</p> : null}
      <div className="actions">
        <button type="button" className="btn" disabled={offset === 0} onClick={() => onPage(Math.max(0, offset - PAGE_SIZE))}>
          Previous page
        </button>
        <button type="button" className="btn" disabled={list.length < PAGE_SIZE} onClick={() => onPage(offset + PAGE_SIZE)}>
          Next page
        </button>
      </div>
    </>
  );
}
