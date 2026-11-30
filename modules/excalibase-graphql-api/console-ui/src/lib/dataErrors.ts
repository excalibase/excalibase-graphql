import type { GraphqlError } from '../api';

const BY_CODE: Record<string, string> = {
  view_as_unavailable: "This engine does not enforce permissions, so it cannot show a role's view.",
  view_as_read_only: 'Viewing as a role is read only. Switch back to service to change rows.',
  role_not_allowed: 'That is not a role of this project.',
  permissions_unavailable: 'The permissions could not be read. Try again in a moment.',
  project_not_found: 'The engine does not serve that project.',
};

/** The engine's refusals in plain words; a code it does not know keeps the engine's own message. */
export const dataErrorText = (errors: GraphqlError[]): string =>
  errors.map((error) => BY_CODE[error.extensions?.code ?? ''] ?? error.message).join(' ');
