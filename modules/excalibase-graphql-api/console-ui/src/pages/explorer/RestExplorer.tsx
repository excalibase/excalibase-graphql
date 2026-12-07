import { getRestSpec } from '../../api';
import { ErrorState, Loading } from '../../components/ui';
import { operationsOf } from '../../lib/openapi';
import { useRequest } from '../../session';
import { OperationCard } from './OperationCard';

interface Props {
  projectId: string;
  viewAs: string;
  userId: string;
}

/** The REST calls of this project, read from the engine's own OpenAPI document for the role being viewed. */
export function RestExplorer({ projectId, viewAs, userId }: Props) {
  const spec = useRequest(() => getRestSpec(projectId, viewAs || undefined, userId), [projectId, viewAs, userId]);
  if (spec.status === 'loading' && !spec.data) {
    return <Loading label="Loading the REST document" />;
  }
  if (spec.status === 'error') {
    return <ErrorState message={spec.error ?? 'The REST document could not be read.'} onRetry={spec.reload} />;
  }
  const operations = operationsOf(spec.data);
  if (operations.length === 0) {
    return <p className="hint">{viewAs ? `${viewAs} can reach no table over REST.` : 'No tables are served over REST.'}</p>;
  }
  return (
    <ul className="operations" aria-label="REST operations">
      {operations.map((operation) => (
        <OperationCard key={`${operation.method} ${operation.path}`} projectId={projectId} viewAs={viewAs} userId={userId} operation={operation} />
      ))}
    </ul>
  );
}
