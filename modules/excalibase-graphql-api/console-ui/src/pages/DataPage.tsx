import { useMemo, useState } from 'react';
import { getDataRoles, runData, type SchemaTable } from '../api';
import { Empty, ErrorState, Loading, PageHeader } from '../components/ui';
import { fieldName, selectQuery, type Filter } from '../lib/dataQuery';
import { hiddenColumns } from '../lib/roles';
import { hrefOf } from '../router';
import { keyOf, useSchema } from '../schema';
import { useProjectId } from '../projectId';
import { useRequest } from '../session';
import { useDocument } from '../workbench';
import { FilterBar } from './data/FilterBar';
import { RowDialog } from './data/RowDialog';
import { DeleteDialog } from './data/DeleteDialog';
import { RowsArea } from './data/RowsArea';
import { SERVICE, ViewAsSelect, viewingAs } from './data/ViewAsSelect';
import { useRowWrites } from './data/useRowWrites';

const PAGE_SIZE = 25;

type Row = Record<string, unknown>;
type Editing = { kind: 'add' } | { kind: 'edit'; row: Row } | { kind: 'delete'; row: Row } | null;

interface BrowserProps {
  projectId: string;
  table: SchemaTable;
}

/** The columns the viewer may read: all of them as service, the role's own when viewing as one. Null when none. */
function readableColumns(table: SchemaTable, viewAs: string, tree: ReturnType<typeof useDocument>['tree']): string[] | null {
  const all = table.columns.map((column) => column.name);
  if (viewAs === SERVICE || !tree) {
    return all;
  }
  const hidden = hiddenColumns(tree, keyOf(table), viewAs, all);
  if (hidden === 'all') {
    return null;
  }
  return hidden === null ? all : all.filter((name) => !hidden.includes(name));
}

function DataBrowser({ projectId, table }: BrowserProps) {
  const workbench = useDocument();
  const roles = useRequest(() => getDataRoles(projectId), [projectId]);
  const [viewAs, setViewAs] = useState(SERVICE);
  const [userId, setUserId] = useState('');
  const [filter, setFilter] = useState<Filter | null>(null);
  const [offset, setOffset] = useState(0);
  const [editing, setEditing] = useState<Editing>(null);
  const [filterProblem, setFilterProblem] = useState<string | null>(null);

  const columns = readableColumns(table, viewAs, workbench.tree);
  const query = useMemo(
    () => (columns ? selectQuery(table, columns, filter ? [filter] : [], { limit: PAGE_SIZE, offset }) : null),
    [table, columns?.join(','), filter, offset], // eslint-disable-line react-hooks/exhaustive-deps
  );
  const rows = useRequest(
    () => (query ? runData(projectId, query, viewAs || undefined, {}, { userId }) : Promise.resolve(null)),
    [projectId, query, viewAs, userId],
  );
  const writes = useRowWrites(projectId, table, columns ?? [], () => {
    setEditing(null);
    rows.reload();
  });

  const readOnly = viewAs !== SERVICE;
  const hasKey = table.columns.some((column) => column.primaryKey);
  const canChange = !readOnly && hasKey;
  const list = (rows.data?.data?.[fieldName(table)] as Row[] | undefined) ?? [];

  function startEditing(next: NonNullable<Editing>) {
    writes.clear();
    setEditing(next);
  }

  function changeViewAs(role: string) {
    setViewAs(role);
    setOffset(0);
    setEditing(null);
  }

  function changeUserId(next: string) {
    setUserId(next);
    setOffset(0);
  }

  function apply(next: Filter | null) {
    try {
      if (next) {
        selectQuery(table, ['x'], [next], { limit: 1, offset: 0 });
      }
      setFilterProblem(null);
      setOffset(0);
      setFilter(next);
    } catch (failure) {
      setFilterProblem(failure instanceof Error ? failure.message : 'That filter cannot be used.');
    }
  }

  return (
    <>
      <PageHeader trail={['Data', table.name]}>
        <ViewAsSelect roles={roles.data?.roles ?? []} value={viewAs} onChange={changeViewAs} userId={userId} onUserIdChange={changeUserId} />
      </PageHeader>
      <div className="content">
        <h1>Data</h1>
        <h2>{table.name}</h2>
        {readOnly ? (
          <p role="status" className="notice warn">
            {viewingAs(viewAs, userId)} Read only: you see what this role sees, and nothing here can be changed.
          </p>
        ) : null}
        <FilterBar key={keyOf(table)} table={table} applied={filter} onApply={apply} />
        {filterProblem ? (
          <p role="alert" className="notice bad">
            {filterProblem}
          </p>
        ) : null}
        {canChange ? (
          <div className="actions">
            <button type="button" className="btn primary" onClick={() => startEditing({ kind: 'add' })}>
              Add row
            </button>
          </div>
        ) : null}
        <RowsArea
          table={table}
          columns={columns}
          viewAs={viewAs}
          rows={rows}
          list={list}
          offset={offset}
          onPage={setOffset}
          onEdit={canChange ? (row) => startEditing({ kind: 'edit', row }) : null}
          onDelete={canChange ? (row) => startEditing({ kind: 'delete', row }) : null}
        />
        {!hasKey && !readOnly ? <p className="hint">This table has no primary key, so its rows can be read here but not edited.</p> : null}
      </div>
      {canChange && (editing?.kind === 'add' || editing?.kind === 'edit') ? (
        <RowDialog
          table={table}
          row={editing.kind === 'edit' ? editing.row : null}
          problem={writes.problem}
          busy={writes.busy}
          onClose={() => setEditing(null)}
          onSave={(values) => void (editing.kind === 'edit' ? writes.update(editing.row, values) : writes.create(values))}
        />
      ) : null}
      {canChange && editing?.kind === 'delete' ? (
        <DeleteDialog table={table} row={editing.row} problem={writes.problem} busy={writes.busy} onClose={() => setEditing(null)} onDelete={() => void writes.remove(editing.row)} />
      ) : null}
    </>
  );
}

/** Browse, filter and edit rows. The viewer is service by default; "View as" shows a role's own view, read only. */
export function DataPage({ arg }: { arg: string }) {
  const schema = useSchema();
  const workbench = useDocument();
  const projectId = useProjectId();
  const tables = schema.data?.tables ?? [];
  const table = tables.find((entry) => keyOf(entry) === arg) ?? (arg === '' ? tables[0] : undefined);

  if (schema.status === 'loading' || (workbench.tree === null && workbench.treeErrors.length === 0)) {
    return <Loading label="Loading" />;
  }
  if (schema.status === 'error') {
    return <ErrorState message={schema.error ?? 'The tables could not be read.'} onRetry={schema.reload} />;
  }
  if (!table) {
    return (
      <>
        <PageHeader trail={['Data']} />
        <div className="content">
          <Empty title={tables.length === 0 ? 'No tables to show' : 'That table is not here'}>
            <p>
              <a href={hrefOf('schema')}>See your tables</a>
            </p>
          </Empty>
        </div>
      </>
    );
  }
  if (!projectId) {
    return (
      <>
        <PageHeader trail={['Data', table.name]} />
        <div className="content">
          <p role="alert" className="notice warn">
            The permissions text does not name a project (projectId), so the engine cannot be asked for rows here.
          </p>
        </div>
      </>
    );
  }
  return <DataBrowser key={keyOf(table)} projectId={projectId} table={table} />;
}
