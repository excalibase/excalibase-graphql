import { useDocument } from './workbench';

/** The project the engine serves, as the permissions text names it; empty when the text does not say. */
export function useProjectId(): string {
  const { tree } = useDocument();
  return typeof tree?.projectId === 'string' ? tree.projectId : '';
}
