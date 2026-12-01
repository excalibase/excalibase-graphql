import { useState } from 'react';
import { Confirmations } from '../components/Confirm';
import { OutcomeView } from '../components/Outcome';
import { ErrorState, Loading, PageHeader } from '../components/ui';
import { listRoles } from '../lib/roles';
import { hrefOf } from '../router';
import { useDocument } from '../workbench';
import { AccessGrid } from './permissions/AccessGrid';
import { HistoryView } from './permissions/HistoryView';
import { RulesView } from './permissions/RulesView';
import { TableView } from './permissions/TableView';
import { YamlView } from './permissions/YamlView';

type View = 'tables' | 'access' | 'rules' | 'yaml' | 'history';
const TABS: Array<{ view: View; arg: string; label: string }> = [
  { view: 'tables', arg: '', label: 'Tables' },
  { view: 'access', arg: 'access', label: 'Access' },
  { view: 'rules', arg: 'rules', label: 'Row rules' },
];
const ADVANCED_TABS: Array<{ view: View; arg: string; label: string }> = [
  { view: 'yaml', arg: 'yaml', label: 'YAML' },
  { view: 'history', arg: 'history', label: 'History' },
];

function viewOf(arg: string): View {
  if (arg === 'rules' || arg.startsWith('rules/')) {
    return 'rules';
  }
  if (arg === 'yaml' || arg === 'history') {
    return arg;
  }
  return arg === '' || arg === 'table' || arg.startsWith('table/') ? 'tables' : 'access';
}

function unsavedText(count: number | null): string {
  if (count === null) {
    return 'Unsaved changes';
  }
  return `${count} unsaved ${count === 1 ? 'change' : 'changes'}`;
}

export function PermissionsPage({ arg }: { arg: string }) {
  const workbench = useDocument();
  const view = viewOf(arg);
  const [advancedOpen, setAdvancedOpen] = useState(false);
  const advanced = advancedOpen || view === 'yaml' || view === 'history';
  const roles = listRoles(workbench.tree, workbench.addedRoles);
  const role = arg.startsWith('@') ? arg.slice(1) : (roles[0] ?? 'user');
  const writable = workbench.meta?.writable === true;
  const title = view === 'access' ? role : ([...TABS, ...ADVANCED_TABS].find((tab) => tab.view === view)?.label ?? '');

  if (workbench.phase === 'loading') {
    return (
      <>
        <PageHeader trail={['Permissions']} />
        <div className="content">
          <Loading label="Reading the permissions" />
        </div>
      </>
    );
  }
  if (workbench.phase === 'error') {
    return (
      <>
        <PageHeader trail={['Permissions']} />
        <div className="content">
          <ErrorState message={workbench.problem ?? ''} onRetry={() => void workbench.reload()} />
        </div>
      </>
    );
  }
  return (
    <>
      <PageHeader trail={['Permissions', title]}>
        {workbench.dirty ? (
          <span className="muted" role="status">
            {unsavedText(workbench.pending ? workbench.pending.length : null)}
          </span>
        ) : null}
        {view === 'access' ? (
          <a className="btn" href={hrefOf('permissions', 'yaml')}>
            View as YAML
          </a>
        ) : null}
        <button type="button" className="btn primary" disabled={!writable || !workbench.dirty} onClick={() => void workbench.save()}>
          Save and apply
        </button>
      </PageHeader>
      <div className="content">
        <nav aria-label="Permissions views" className="tabs">
          {[...TABS, ...(advanced ? ADVANCED_TABS : [])].map((tab) => (
            <a key={tab.view} className="tab" href={hrefOf('permissions', tab.arg === 'access' ? `@${role}` : tab.arg)} aria-current={tab.view === view ? 'page' : undefined}>
              {tab.label}
            </a>
          ))}
          <button type="button" className="tab" aria-expanded={advanced} disabled={view === 'yaml' || view === 'history'} onClick={() => setAdvancedOpen(!advancedOpen)}>
            Advanced
          </button>
        </nav>
        <div className="actions">
          <button type="button" className="btn" onClick={workbench.exportDocument}>
            Export
          </button>
          {workbench.dirty ? (
            <button type="button" className="btn quiet" onClick={workbench.discard}>
              Discard edits
            </button>
          ) : null}
          <span className="hint" role="status">
            {writable ? (workbench.dirty ? 'You have unsaved edits.' : 'No unsaved edits.') : 'Read-only source: edits cannot be saved here. Export saves a copy as a file.'}
          </span>
        </div>
        <OutcomeView outcome={workbench.outcome} theirs={workbench.theirs} handlers={{ onTakeTheirs: () => void workbench.takeTheirs(), onOverwrite: workbench.overwrite }} />
        {view === 'tables' ? <TableView arg={arg} /> : null}
        {view === 'access' ? <AccessGrid key={role} role={role} /> : null}
        {view === 'rules' ? <RulesView arg={arg} /> : null}
        {view === 'yaml' ? <YamlView /> : null}
        {view === 'history' ? <HistoryView /> : null}
      </div>
      <Confirmations />
    </>
  );
}
