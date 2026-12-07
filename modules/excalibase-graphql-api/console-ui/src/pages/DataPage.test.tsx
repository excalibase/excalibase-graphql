import { screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { DOC, healthy, META, type Reply, type Routes } from '../test/engine';
import { openConsole } from '../test/render';

const ROWS = [
  { id: 1, customer_id: 5, internal_note: 'vip' },
  { id: 2, customer_id: 6, internal_note: null },
];
const TREE = { ...DOC, projectId: 'my-app' };
const GRAPHQL = 'POST /data/my-app/graphql';

interface Sent {
  query: string;
  viewAs: string | undefined;
  viewAsUser: string | undefined;
}

/** A healthy engine whose data endpoint records what it was asked and answers with the rows. */
function withData(answer: (sent: Sent) => Reply = () => ({ body: { data: { publicOrders: ROWS } } })): { routes: Routes; sent: Sent[] } {
  const sent: Sent[] = [];
  const routes = healthy({
    'POST /parse': { body: { valid: true, tree: TREE } },
    'GET /data/my-app/roles': { body: { roles: [{ name: 'anon' }, { name: 'user' }] } },
    [GRAPHQL]: ({ body, headers }) => {
      const entry = {
        query: (JSON.parse(body ?? '{}') as { query: string }).query,
        viewAs: headers['X-Excalibase-View-As'],
        viewAsUser: headers['X-Excalibase-View-As-User'],
      };
      sent.push(entry);
      return answer(entry);
    },
  });
  return { routes, sent };
}

describe('the data page', () => {
  it('shows the rows of the table as service, with the way to change them', async () => {
    const { routes, sent } = withData();
    await openConsole('#/data/public.orders', routes);

    const grid = await screen.findByRole('table', { name: 'Rows of orders' });
    expect(within(grid).getByRole('cell', { name: 'vip' })).toBeVisible();
    expect(sent[0]?.viewAs).toBeUndefined();
    expect(sent[0]?.query).toBe('{ publicOrders(limit: 25, offset: 0) { id customer_id internal_note } }');
    expect(screen.getByRole('button', { name: 'Add row' })).toBeVisible();
    expect(screen.getAllByRole('button', { name: /^Edit row/ })).toHaveLength(2);
  });

  it('filters by a column and an operator, and says what it asked for', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.selectOptions(screen.getByLabelText('Filter column'), 'customer_id');
    await user.selectOptions(screen.getByLabelText('Filter operator'), 'gte');
    await user.type(screen.getByLabelText('Filter value'), '5');
    await user.click(screen.getByRole('button', { name: 'Apply filter' }));

    await waitFor(() => expect(sent.at(-1)?.query).toContain('where: {customer_id: {gte: 5}}'));
  });

  it('does not send a filter value that does not fit the column', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });
    const before = sent.length;

    await user.selectOptions(screen.getByLabelText('Filter column'), 'customer_id');
    await user.type(screen.getByLabelText('Filter value'), '5) {{ id }} }}');
    await user.click(screen.getByRole('button', { name: 'Apply filter' }));

    expect(await screen.findByRole('alert')).toHaveTextContent('Enter a number.');
    expect(sent).toHaveLength(before);
  });

  it('pages forward by the page size', async () => {
    const page = Array.from({ length: 25 }, (_, index) => ({ id: index, customer_id: 1, internal_note: 'x' }));
    const { routes, sent } = withData(() => ({ body: { data: { publicOrders: page } } }));
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.click(screen.getByRole('button', { name: 'Next page' }));

    await waitFor(() => expect(sent.at(-1)?.query).toContain('offset: 25'));
  });
});

describe('viewing as a role', () => {
  it('offers the roles the engine lists, and the default is service', async () => {
    const { routes } = withData();
    await openConsole('#/data/public.orders', routes);

    const choice = await screen.findByLabelText('View as');
    expect(within(choice).getAllByRole('option').map((option) => option.textContent)).toEqual(['Service (full access)', 'anon', 'user']);
    expect(choice).toHaveValue('');
  });

  it('is labelled read-only, sends the role, leaves out columns the role cannot read, and shows no way to change rows', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.selectOptions(screen.getByLabelText('View as'), 'user');

    expect(await screen.findByText(/Viewing as user\. Read only/)).toBeVisible();
    await waitFor(() => expect(sent.at(-1)?.viewAs).toBe('user'));
    expect(sent.at(-1)?.query).toBe('{ publicOrders(limit: 25, offset: 0) { id customer_id } }');
    expect(screen.queryByRole('button', { name: 'Add row' })).toBeNull();
    expect(screen.queryByRole('button', { name: /^Edit row/ })).toBeNull();
    expect(screen.queryByRole('button', { name: /^Delete row/ })).toBeNull();
  });

  it('offers no user id as service: a user id only goes with a role', async () => {
    const { routes } = withData();
    await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    expect(screen.queryByLabelText('User id')).toBeNull();
  });

  it('sends the user id typed with the role, so a rule on the signed-in user shows that user\'s rows', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.selectOptions(screen.getByLabelText('View as'), 'user');
    await waitFor(() => expect(sent.at(-1)?.viewAs).toBe('user'));
    expect(sent.at(-1)?.viewAsUser).toBeUndefined();
    await user.type(screen.getByLabelText('User id'), '  u-7 {Enter}');

    await waitFor(() => expect(sent.at(-1)?.viewAsUser).toBe('u-7'));
    expect(sent.at(-1)?.viewAs).toBe('user');
    expect(screen.getByRole('status')).toHaveTextContent('Viewing as user with user id u-7');
  });

  it('sends no user id once the field is cleared', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });
    await user.selectOptions(screen.getByLabelText('View as'), 'user');
    await user.type(screen.getByLabelText('User id'), 'u-7{Enter}');
    await waitFor(() => expect(sent.at(-1)?.viewAsUser).toBe('u-7'));

    await user.clear(screen.getByLabelText('User id'));
    await user.tab();

    await waitFor(() => expect(sent.at(-1)?.viewAsUser).toBeUndefined());
    expect(sent.at(-1)?.viewAs).toBe('user');
  });

  it('says a role that cannot read the table sees nothing, without asking the engine', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });
    const before = sent.length;

    await user.selectOptions(screen.getByLabelText('View as'), 'anon');

    expect(await screen.findByText(/anon cannot read this table/)).toBeVisible();
    expect(sent).toHaveLength(before);
  });

  it('says so in plain words when the engine cannot enforce roles', async () => {
    const { routes } = withData(({ viewAs }) =>
      viewAs ? { status: 409, body: { errors: [{ message: 'x', extensions: { code: 'view_as_unavailable' } }] } } : { body: { data: { publicOrders: ROWS } } },
    );
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.selectOptions(screen.getByLabelText('View as'), 'user');

    expect(await screen.findByRole('alert')).toHaveTextContent('This engine does not enforce permissions, so it cannot show a role\'s view.');
  });
});

describe('changing rows as service', () => {
  it('adds a row from the values typed, leaving blanks out', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.click(screen.getByRole('button', { name: 'Add row' }));
    await user.type(screen.getByLabelText('customer_id'), '9');
    await user.click(screen.getByRole('button', { name: 'Save row' }));

    await waitFor(() => expect(sent.some((entry) => entry.query === 'mutation { createPublicOrders(input: {customer_id: 9}) { id customer_id internal_note } }')).toBe(true));
  });

  it('updates only what changed, by primary key', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.click(screen.getByRole('button', { name: 'Edit row 1' }));
    const note = screen.getByLabelText('internal_note');
    await user.clear(note);
    await user.type(note, 'gold');
    await user.click(screen.getByRole('button', { name: 'Save row' }));

    await waitFor(() =>
      expect(sent.some((entry) => entry.query === 'mutation { updatePublicOrders(input: {id: 1, internal_note: "gold"}) { id customer_id internal_note } }')).toBe(true),
    );
  });

  it('asks before it deletes, and deletes by primary key', async () => {
    const { routes, sent } = withData();
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.click(screen.getByRole('button', { name: 'Delete row 2' }));
    expect(sent.some((entry) => entry.query.startsWith('mutation'))).toBe(false);
    await user.click(screen.getByRole('button', { name: 'Delete this row' }));

    await waitFor(() => expect(sent.some((entry) => entry.query === 'mutation { deletePublicOrders(input: {id: 2}) { id customer_id internal_note } }')).toBe(true));
  });

  it('shows the engine\'s refusal of a write and keeps the form open', async () => {
    const { routes } = withData(({ query }) =>
      query.startsWith('mutation')
        ? { body: { errors: [{ message: 'A written row does not pass the role\'s permission check', extensions: { code: 'permission_check_failed' } }] } }
        : { body: { data: { publicOrders: ROWS } } },
    );
    const { user } = await openConsole('#/data/public.orders', routes);
    await screen.findByRole('table', { name: 'Rows of orders' });

    await user.click(screen.getByRole('button', { name: 'Add row' }));
    await user.type(screen.getByLabelText('customer_id'), '9');
    await user.click(screen.getByRole('button', { name: 'Save row' }));

    expect(await screen.findByText(/does not pass the role's permission check/)).toBeVisible();
    expect(screen.getByLabelText('customer_id')).toBeVisible();
  });
});

describe('without what it needs', () => {
  it('says so when the permissions text names no project', async () => {
    await openConsole('#/data/public.orders');

    expect(await screen.findByText(/does not name a project/)).toBeVisible();
  });

  it('uses the project the engine names when the text of a rules file carries none', async () => {
    const { routes, sent } = withData();
    const file = { orders: { user: { select: true } } };
    const served = { ...routes, 'GET /metadata': { body: { ...META, projectId: 'my-app' } }, 'POST /parse': { body: { valid: true, tree: file } } };
    await openConsole('#/data/public.orders', served);

    expect(await screen.findByRole('table', { name: 'Rows of orders' })).toBeVisible();
    expect(sent.length).toBeGreaterThan(0);
    expect(screen.queryByText(/does not name a project/)).toBeNull();
  });

  it('asks to pick a table when none is chosen', async () => {
    const { routes } = withData();
    await openConsole('#/data', routes);

    expect(await screen.findByRole('heading', { name: 'orders' })).toBeVisible();
  });
});

describe('a collection of a document database', () => {
  const COLLECTIONS = {
    tables: [
      {
        schema: 'shop',
        name: 'orders',
        kind: 'table',
        document: true,
        columns: [
          { name: 'id', type: 'objectid', primaryKey: true, ruleOperators: ['_eq', '_neq', '_in', '_nin', '_is_null'] },
          { name: 'total', type: 'int4', primaryKey: false, ruleOperators: ['_eq', '_neq', '_gt', '_gte', '_lt', '_lte', '_in', '_is_null'] },
        ],
        references: [],
        referencedBy: [],
      },
    ],
    functions: [],
  };

  it('is read by its own name and offers only the comparisons the engine has', async () => {
    const { routes, sent } = withData(() => ({ body: { data: { orders: [{ id: 'a1', total: 5 }] } } }));
    const { user } = await openConsole('#/data/shop.orders', { ...routes, 'GET /schema': { body: COLLECTIONS } });

    expect(await screen.findByRole('cell', { name: 'a1' })).toBeVisible();
    expect(sent[0]?.query).toBe('{ orders(limit: 25, offset: 0) { id total } }');
    const operators = within(screen.getByRole('combobox', { name: 'Filter operator' })).getAllByRole('option').map((option) => option.textContent);
    expect(operators).toEqual(['eq', 'neq', 'isNull']);

    await user.selectOptions(screen.getByRole('combobox', { name: 'Filter column' }), 'total');
    const numeric = within(screen.getByRole('combobox', { name: 'Filter operator' })).getAllByRole('option').map((option) => option.textContent);
    expect(numeric).toEqual(['eq', 'neq', 'gt', 'gte', 'lt', 'lte', 'isNull']);
  });
});
