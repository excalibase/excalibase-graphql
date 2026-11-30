import { useState } from 'react';
import { ApiError, runData, type SchemaTable } from '../../api';
import { dataErrorText } from '../../lib/dataErrors';
import { createMutation, deleteMutation, updateMutation } from '../../lib/dataQuery';
import { UNREACHABLE } from '../../lib/outcome';
import type { RowValues } from './RowDialog';

/** Writes as service: each call runs one mutation and says whether it went through, with the reason when it did not. */
export function useRowWrites(projectId: string, table: SchemaTable, returning: string[], onDone: () => void) {
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function run(build: () => string): Promise<boolean> {
    setBusy(true);
    setProblem(null);
    try {
      const reply = await runData(projectId, build());
      if (reply.errors?.length) {
        setProblem(dataErrorText(reply.errors));
        return false;
      }
      onDone();
      return true;
    } catch (failure) {
      setProblem(failure instanceof ApiError || failure instanceof Error ? failure.message : UNREACHABLE);
      return false;
    } finally {
      setBusy(false);
    }
  }

  const keyOf = (row: Record<string, unknown>): Record<string, string> =>
    Object.fromEntries(table.columns.filter((column) => column.primaryKey).map((column) => [column.name, String(row[column.name])]));

  return {
    problem,
    busy,
    clear: () => setProblem(null),
    create: (values: RowValues) => run(() => createMutation(table, values, returning)),
    update: (row: Record<string, unknown>, values: RowValues) => run(() => updateMutation(table, keyOf(row), values, returning)),
    remove: (row: Record<string, unknown>) => run(() => deleteMutation(table, keyOf(row), returning)),
  };
}
