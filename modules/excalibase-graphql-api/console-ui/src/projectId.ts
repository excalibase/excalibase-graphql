import { useDocument } from './workbench';

/** The project the engine serves, as the engine names it, else as the permissions text does; empty when neither says. */
export function useProjectId(): string {
  const { tree, meta } = useDocument();
  if (typeof meta?.projectId === 'string' && meta.projectId !== '') {
    return meta.projectId;
  }
  return typeof tree?.projectId === 'string' ? tree.projectId : '';
}
