import { useState } from 'react';
import { getDataRoles } from '../api';
import { PageHeader } from '../components/ui';
import { hrefOf } from '../router';
import { useRequest } from '../session';
import { useProjectId } from '../projectId';
import { useThemeChoice, type Theme } from '../theme';
import { GraphqlExplorer } from './explorer/GraphqlExplorer';
import { RestExplorer } from './explorer/RestExplorer';
import { SERVICE, ViewAsSelect, viewingAs } from './data/ViewAsSelect';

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
  const [userId, setUserId] = useState('');
  const rest = arg === 'rest';

  return (
    <>
      <PageHeader trail={['API explorer', rest ? 'REST' : 'GraphQL']}>
        <ViewAsSelect roles={roles.data?.roles ?? []} value={viewAs} onChange={setViewAs} userId={userId} onUserIdChange={setUserId} />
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
            {viewingAs(viewAs, userId)} Read only: you get what this role gets, and a request that changes data is refused.
          </p>
        ) : null}
        <Surface projectId={projectId} rest={rest} viewer={{ viewAs, userId }} dark={prefersDark(theme)} />
      </div>
    </>
  );
}

interface Viewer {
  viewAs: string;
  userId: string;
}

function Surface({ projectId, rest, viewer, dark }: { projectId: string; rest: boolean; viewer: Viewer; dark: boolean }) {
  if (!projectId) {
    return (
      <p role="alert" className="notice warn">
        The permissions text does not name a project (projectId), so the engine cannot be asked here.
      </p>
    );
  }
  return rest ? (
    <RestExplorer projectId={projectId} viewAs={viewer.viewAs} userId={viewer.userId} />
  ) : (
    <GraphqlExplorer projectId={projectId} viewAs={viewer.viewAs} userId={viewer.userId} dark={dark} />
  );
}
