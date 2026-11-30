import { useState } from 'react';
import { getDataRoles } from '../api';
import { PageHeader } from '../components/ui';
import { hrefOf } from '../router';
import { useRequest } from '../session';
import { useProjectId } from '../projectId';
import { useThemeChoice, type Theme } from '../theme';
import { GraphqlExplorer } from './explorer/GraphqlExplorer';
import { RestExplorer } from './explorer/RestExplorer';
import { SERVICE, ViewAsSelect } from './data/ViewAsSelect';

const TABS = [
  { arg: '', label: 'GraphQL' },
  { arg: 'rest', label: 'REST' },
];

const prefersDark = (theme: Theme): boolean =>
  theme === 'dark' || (theme === 'system' && window.matchMedia('(prefers-color-scheme: dark)').matches);

/**
 * Try the engine's GraphQL and REST calls, as service or as a role. Which role runs is the engine's decision on the
 * name picked here: the page sends the name only, and the engine refuses a write made while viewing as one.
 */
export function ExplorerPage({ arg }: { arg: string }) {
  const projectId = useProjectId();
  const { theme } = useThemeChoice();
  const roles = useRequest(() => (projectId ? getDataRoles(projectId) : Promise.resolve({ roles: [] })), [projectId]);
  const [viewAs, setViewAs] = useState(SERVICE);
  const rest = arg === 'rest';

  return (
    <>
      <PageHeader trail={['API explorer', rest ? 'REST' : 'GraphQL']}>
        <ViewAsSelect roles={roles.data?.roles ?? []} value={viewAs} onChange={setViewAs} />
      </PageHeader>
      <div className="content explorer">
        <h1>API explorer</h1>
        <nav aria-label="API views" className="tabs">
          {TABS.map((tab) => (
            <a key={tab.label} className="tab" href={hrefOf('explorer', tab.arg)} aria-current={(tab.arg === 'rest') === rest ? 'page' : undefined}>
              {tab.label}
            </a>
          ))}
        </nav>
        {viewAs !== SERVICE ? (
          <p role="status" className="notice warn">
            Viewing as {viewAs}. Read only: you get what this role gets, and a request that changes data is refused.
          </p>
        ) : null}
        <Surface projectId={projectId} rest={rest} viewAs={viewAs} dark={prefersDark(theme)} />
      </div>
    </>
  );
}

function Surface({ projectId, rest, viewAs, dark }: { projectId: string; rest: boolean; viewAs: string; dark: boolean }) {
  if (!projectId) {
    return (
      <p role="alert" className="notice warn">
        The permissions text does not name a project (projectId), so the engine cannot be asked here.
      </p>
    );
  }
  return rest ? <RestExplorer projectId={projectId} viewAs={viewAs} /> : <GraphqlExplorer projectId={projectId} viewAs={viewAs} dark={dark} />;
}
