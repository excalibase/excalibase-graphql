import { screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { DOC, healthy, type Reply, type Routes } from '../test/engine';
import { openConsole } from '../test/render';

// GraphiQL needs a real layout; what the page owes it (the fetcher, the storage, the switches) is checked here, and
// the editor itself in the browser test.
const graphiql = vi.hoisted(() => ({ props: null as Record<string, unknown> | null }));
vi.mock('graphiql', () => ({
  GraphiQL: (props: Record<string, unknown>) => {
    graphiql.props = props;
    return <div data-testid="graphiql" />;
  },
}));
vi.mock('@graphiql/plugin-explorer', () => ({ explorerPlugin: () => ({ title: 'explorer' }) }));

const TREE = { ...DOC, projectId: 'my-app' };
const REST = 'GET /data/my-app/rest';
const SPEC = {
  openapi: '3.0.3',
  paths: {
    '/orders': {
      get: { summary: 'List orders', parameters: [{ name: 'select', in: 'query', required: false, description: 'Columns to return' }] },
      post: { summary: 'Create orders', requestBody: { content: { 'application/json': { schema: { $ref: '#/components/schemas/Orders' } } } } },
      delete: { summary: 'Delete orders' },
    },
  },
  components: { schemas: { Orders: { type: 'object', properties: { owner: { type: 'string' } } } } },
};

interface Sent {
  method: string;
  path: string;
  body: string | undefined;
  viewAs: string | undefined;
  viewAsUser?: string;
}

function withEngine(answers: Routes = {}): { routes: Routes; sent: Sent[] } {
  const sent: Sent[] = [];
  const record = (method: string, path: string, reply: Reply) => ({ body, headers }: { body: string | undefined; headers: Record<string, string> }) => {
    sent.push({ method, path, body, viewAs: headers['X-Excalibase-View-As'], viewAsUser: headers['X-Excalibase-View-As-User'] });
    return reply;
  };
  const routes = healthy({
    'POST /parse': { body: { valid: true, tree: TREE } },
    'GET /data/my-app/roles': { body: { roles: [{ name: 'anon' }, { name: 'user' }] } },
    [REST]: record('GET', '/rest', { body: SPEC }),
    'GET /data/my-app/rest/orders?select=id': record('GET', '/rest/orders?select=id', { body: [{ id: 1 }] }),
    'POST /data/my-app/rest/orders': record('POST', '/rest/orders', { status: 201, body: [] }),
    'POST /data/my-app/graphql': ({ body, headers }) => {
      sent.push({ method: 'POST', path: '/graphql', body, viewAs: headers['X-Excalibase-View-As'], viewAsUser: headers['X-Excalibase-View-As-User'] });
      return { body: { data: { ok: true } } };
    },
    ...answers,
  });
  return { routes, sent };
}

const fetcherOf = () => graphiql.props?.fetcher as (params: Record<string, unknown>) => Promise<unknown>;

describe('the API explorer, GraphQL', () => {
  it('opens GraphiQL with the explorer, and keeps nothing in the browser', async () => {
    const { routes } = withEngine();
    await openConsole('#/explorer', routes);

    expect(await screen.findByTestId('graphiql')).toBeInTheDocument();
    expect(graphiql.props?.isHeadersEditorEnabled).toBe(false);
    expect(graphiql.props?.shouldPersistHeaders).toBe(false);
    expect(graphiql.props?.plugins).toHaveLength(1);
    const storage = graphiql.props?.storage as Storage;
    storage.setItem('graphiql:query', '{ secret }');
    expect(storage.getItem('graphiql:query')).toBe('{ secret }');
    expect(window.localStorage.getItem('graphiql:query')).toBeNull();
    expect(window.sessionStorage.getItem('graphiql:query')).toBeNull();
  });

  it('sends the editor query to this engine as service, naming no role', async () => {
    const { routes, sent } = withEngine();
    await openConsole('#/explorer', routes);
    await screen.findByTestId('graphiql');

    await fetcherOf()({ query: '{ ping }', variables: { a: 1 }, operationName: 'Q' });

    expect(sent).toEqual([{ method: 'POST', path: '/graphql', body: JSON.stringify({ query: '{ ping }', variables: { a: 1 }, operationName: 'Q' }), viewAs: undefined }]);
  });

  it('runs as the role picked, by naming it to the engine, and never by a header of its own', async () => {
    const { routes, sent } = withEngine();
    const { user } = await openConsole('#/explorer', routes);
    await screen.findByTestId('graphiql');

    await user.selectOptions(await screen.findByLabelText('View as'), 'user');
    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('Viewing as user'));
    await fetcherOf()({ query: '{ ping }' });

    expect(sent.at(-1)?.viewAs).toBe('user');
  });

  it('runs as the role and the user id typed, and as the role alone when no id is given', async () => {
    const { routes, sent } = withEngine();
    const { user } = await openConsole('#/explorer', routes);
    await screen.findByTestId('graphiql');

    await user.selectOptions(await screen.findByLabelText('View as'), 'user');
    await fetcherOf()({ query: '{ ping }' });
    expect(sent.at(-1)).toMatchObject({ viewAs: 'user', viewAsUser: undefined });
    await user.type(screen.getByLabelText('User id'), 'u-7{Enter}');
    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('with user id u-7'));
    await fetcherOf()({ query: '{ ping }' });

    expect(sent.at(-1)).toMatchObject({ viewAs: 'user', viewAsUser: 'u-7' });
  });

  it('shows the engine refusal of a write under a role as a GraphQL error', async () => {
    const refusal = { errors: [{ message: 'Viewing as a role is read-only', extensions: { code: 'view_as_read_only' } }] };
    const { routes } = withEngine({ 'POST /data/my-app/graphql': { status: 403, body: refusal } });
    await openConsole('#/explorer', routes);
    await screen.findByTestId('graphiql');

    await expect(fetcherOf()({ query: 'mutation { x }' })).resolves.toEqual(refusal);
  });

  it('says so when the permissions text names no project', async () => {
    const { routes } = withEngine({ 'POST /parse': { body: { valid: true, tree: DOC } } });
    await openConsole('#/explorer', routes);

    expect(await screen.findByRole('alert')).toHaveTextContent('does not name a project');
    expect(screen.queryByTestId('graphiql')).toBeNull();
  });
});

describe('the API explorer, REST', () => {
  it('lists the operations of the engine document, as the viewer sees them', async () => {
    const { routes, sent } = withEngine();
    await openConsole('#/explorer/rest', routes);

    const list = await screen.findByRole('list', { name: 'REST operations' });
    expect(within(list).getAllByRole('listitem')).toHaveLength(3);
    expect(within(list).getByText('List orders')).toBeVisible();
    expect(sent[0]).toMatchObject({ path: '/rest', viewAs: undefined });
  });

  it('sends a try-it request to the engine endpoint and shows the status and body', async () => {
    const { routes, sent } = withEngine();
    const { user } = await openConsole('#/explorer/rest', routes);
    const item = (await screen.findByText('List orders')).closest('li') as HTMLElement;

    await user.type(within(item).getByLabelText('select'), 'id');
    await user.click(within(item).getByRole('button', { name: 'Send' }));

    expect(await within(item).findByText('200')).toBeVisible();
    expect(within(item).getByText(/"id": 1/)).toBeVisible();
    expect(sent.at(-1)).toMatchObject({ method: 'GET', path: '/rest/orders?select=id', viewAs: undefined });
  });

  it('sends a body for a write as service', async () => {
    const { routes, sent } = withEngine();
    const { user } = await openConsole('#/explorer/rest', routes);
    const item = (await screen.findByText('Create orders')).closest('li') as HTMLElement;

    await user.click(within(item).getByRole('button', { name: 'Send' }));

    expect(await within(item).findByText('201')).toBeVisible();
    expect(sent.at(-1)).toMatchObject({ method: 'POST', path: '/rest/orders', body: '{\n  "owner": ""\n}' });
  });

  it('loads the document again for the role picked, and turns writes off with the reason', async () => {
    const { routes, sent } = withEngine();
    const { user } = await openConsole('#/explorer/rest', routes);
    await screen.findByText('Create orders');

    await user.selectOptions(screen.getByLabelText('View as'), 'user');

    await waitFor(() => expect(sent.filter((call) => call.path === '/rest').at(-1)?.viewAs).toBe('user'));
    const item = (await screen.findByText('Create orders')).closest('li') as HTMLElement;
    expect(within(item).getByRole('button', { name: 'Send' })).toBeDisabled();
    expect(within(item).getByText(/read only/i)).toBeVisible();
    expect(within(screen.getByText('List orders').closest('li') as HTMLElement).getByRole('button', { name: 'Send' })).toBeEnabled();
  });

  it('reads the document and sends a try-it request as the role and the user id typed', async () => {
    const { routes, sent } = withEngine();
    const { user } = await openConsole('#/explorer/rest', routes);
    await screen.findByText('List orders');

    await user.selectOptions(screen.getByLabelText('View as'), 'user');
    await user.type(screen.getByLabelText('User id'), 'u-7{Enter}');
    await waitFor(() => expect(sent.filter((call) => call.path === '/rest').at(-1)).toMatchObject({ viewAs: 'user', viewAsUser: 'u-7' }));
    const item = (await screen.findByText('List orders')).closest('li') as HTMLElement;
    await user.type(within(item).getByLabelText('select'), 'id');
    await user.click(within(item).getByRole('button', { name: 'Send' }));

    await within(item).findByText('200');
    expect(sent.at(-1)).toMatchObject({ path: '/rest/orders?select=id', viewAs: 'user', viewAsUser: 'u-7' });
  });

  it('refuses a path that is not a plain table or function name, without sending anything', async () => {
    const spec = { paths: { '/../admin': { get: { summary: 'Sneaky' } } } };
    const { routes, sent } = withEngine({ [REST]: { body: spec } });
    const { user } = await openConsole('#/explorer/rest', routes);
    const item = (await screen.findByText('Sneaky')).closest('li') as HTMLElement;
    const before = sent.length;

    await user.click(within(item).getByRole('button', { name: 'Send' }));

    expect(await within(item).findByRole('alert')).toHaveTextContent('cannot be requested');
    expect(sent).toHaveLength(before);
  });

  it('shows a document the engine could not give as an error with a retry', async () => {
    const { routes } = withEngine({ [REST]: { status: 503, body: { error: 'permissions_unavailable' } } });
    await openConsole('#/explorer/rest', routes);

    expect(await screen.findByRole('button', { name: 'Try again' })).toBeVisible();
  });
});
