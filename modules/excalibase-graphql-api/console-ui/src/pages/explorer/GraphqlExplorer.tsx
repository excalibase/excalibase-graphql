import { GraphiQL } from 'graphiql';
import { explorerPlugin } from '@graphiql/plugin-explorer';
import 'graphiql/style.css';
import '@graphiql/plugin-explorer/dist/style.css';
import { useMemo, type ComponentProps } from 'react';
import { runData } from '../../api';
import { MemoryStorage } from './memoryStorage';

type Fetcher = NonNullable<ComponentProps<typeof GraphiQL>['fetcher']>;

interface Props {
  projectId: string;
  /** The role to run as; empty is service. The engine checks it against its own list. */
  viewAs: string;
  /** The user id sent with the role; empty sends none. */
  userId: string;
  dark: boolean;
}

/**
 * GraphiQL with the explorer, talking to this engine's admin-port endpoint and nowhere else: the fetcher takes the
 * query, variables and operation name from the editor and ignores any address or header the editor could hold. The
 * headers editor is off and nothing is persisted, so no secret is typed into or kept by it.
 */
export function GraphqlExplorer({ projectId, viewAs, userId, dark }: Props) {
  const storage = useMemo(() => new MemoryStorage(), []);
  const plugins = useMemo(() => [explorerPlugin()], []);
  const fetcher = useMemo<Fetcher>(
    () => (params) =>
      runData(projectId, params.query, viewAs || undefined, { variables: params.variables, operationName: params.operationName }, { userId }),
    [projectId, viewAs, userId],
  );
  return (
    <div className="graphiql-host">
      <GraphiQL
        key={`${projectId}:${viewAs}`}
        fetcher={fetcher}
        storage={storage}
        plugins={plugins}
        isHeadersEditorEnabled={false}
        shouldPersistHeaders={false}
        forcedTheme={dark ? 'dark' : 'light'}
      />
    </div>
  );
}
