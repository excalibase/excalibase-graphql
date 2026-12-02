import { screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { USER_VARIABLE } from '../../lib/ruleBuilder';
import { healthy } from '../../test/engine';
import { openConsole } from '../../test/render';

const OWN = { customer_id: { _eq: USER_VARIABLE } };
const TREE = {
  projectId: 'my-app',
  tables: [{ table: 'public.orders', role: 'user', select: { filter: OWN, columns: ['id', 'customer_id', 'internal_note'] } }],
};
const withTree = (tree: unknown = TREE, more = {}) => healthy({ 'POST /parse': { body: { valid: true, tree } }, ...more });
const RULES = '#/permissions/rules%2Fpublic.orders%2Fuser%2Fselect%2Ffilter';

describe('the row-rule builder', () => {
  it('shows the rule a role has as tests, in words and as the line the file holds', async () => {
    await openConsole(RULES, withTree());

    expect(await screen.findByRole('heading', { name: 'Row rules' })).toBeVisible();
    expect(await screen.findByLabelText('Column')).toHaveValue('customer_id');
    expect(screen.getByLabelText('the signed-in user')).toBeChecked();
    expect(screen.getByText('customer_id is the signed-in user')).toBeVisible();
    expect(screen.getByLabelText('The rule as the file holds it')).toHaveTextContent(`filter: {"customer_id":{"_eq":"${USER_VARIABLE}"}}`);
    expect(screen.getByRole('button', { name: 'Apply to the draft' })).toBeDisabled();
  });

  it('offers a column only the comparisons its type takes', async () => {
    const { user } = await openConsole(RULES, withTree());
    const column = await screen.findByLabelText('Column');

    await user.selectOptions(column, 'internal_note');
    const choices = within(screen.getByLabelText('Comparison')).getAllByRole('option').map((option) => option.textContent);
    expect(choices).toContain('matches');

    await user.selectOptions(column, 'id');
    const numeric = within(screen.getByLabelText('Comparison')).getAllByRole('option').map((option) => option.textContent);
    expect(numeric).toContain('is greater than');
    expect(numeric).not.toContain('matches');
  });

  it('builds own rows only from nothing and applies it to the draft as one unsaved change', async () => {
    const empty = { projectId: 'my-app', tables: [] };
    const { user } = await openConsole('#/permissions/rules%2Fpublic.orders%2Fuser%2Fselect%2Ffilter', withTree(empty));
    await screen.findByRole('heading', { name: 'Row rules' });

    await user.click(await screen.findByRole('button', { name: 'Add a test' }));
    await user.selectOptions(screen.getByLabelText('Column'), 'customer_id');
    await user.click(screen.getByLabelText('the signed-in user'));

    expect(screen.getByLabelText('The rule as the file holds it')).toHaveTextContent(`filter: {"customer_id":{"_eq":"${USER_VARIABLE}"}}`);
    expect(screen.getByText(/also lets user read orders/)).toBeVisible();
    await user.click(screen.getByRole('button', { name: 'Apply to the draft' }));

    expect(await screen.findByText('1 unsaved change')).toBeVisible();
  });

  it('says what is wrong with a test and holds the draft back until it is fixed', async () => {
    const { user } = await openConsole(RULES, withTree());
    await screen.findByLabelText('Column');
    await user.click(screen.getByLabelText('the signed-in user'));

    expect(await screen.findByRole('alert')).toHaveTextContent('customer_id: enter a value.');
    expect(screen.getByRole('button', { name: 'Apply to the draft' })).toBeDisabled();
  });

  it('adds a group with its own all-or-any choice', async () => {
    const { user } = await openConsole(RULES, withTree());
    await screen.findByLabelText('Column');

    await user.click(screen.getByRole('button', { name: 'Add a group' }));

    expect(await screen.findByLabelText('This group needs')).toBeVisible();
    expect(screen.getByRole('alert')).toHaveTextContent('A group has no tests');
  });

  it('does not pretend to show a rule it cannot: it points to the YAML and lets the person start over', async () => {
    const hard = { ...TREE, tables: [{ ...TREE.tables[0], select: { filter: { _not: { id: { _eq: 1 } } }, columns: '*' } }] };
    const { user } = await openConsole(RULES, withTree(hard));

    expect(await screen.findByText(/uses something the builder does not show/)).toBeVisible();
    expect(screen.getByRole('link', { name: 'Open the YAML view' })).toBeVisible();
    expect(screen.queryByLabelText('Column')).toBeNull();
    await user.click(screen.getByRole('button', { name: 'Start a new rule' }));
    expect(await screen.findByRole('button', { name: 'Add a test' })).toBeVisible();
  });

  it('tells a database that cannot enforce rules that there is no builder', async () => {
    const plain = { tables: [{ schema: 'public', name: 'orders', kind: 'table', columns: [{ name: 'id', type: 'int8', primaryKey: true }] }], functions: [] };
    await openConsole(RULES, withTree(TREE, { 'GET /schema': { body: plain } }));

    expect(await screen.findByText(/cannot tell which comparisons/)).toBeVisible();
  });

  it('is linked from the grid rule panel for a rule written by hand', async () => {
    const { user } = await openConsole('#/permissions/%40user', withTree());

    await user.click(await screen.findByRole('button', { name: /user can read orders: Some columns|user can read orders: Some rows/ }));

    expect(await screen.findByRole('link', { name: 'Open in the row-rule builder' })).toHaveAttribute(
      'href',
      '#/permissions/rules%2Fpublic.orders%2Fuser%2Fselect%2Ffilter',
    );
  });
});

describe('testing a rule as a role', () => {
  const rows = { data: { publicOrders: [{ id: 1, customer_id: 7, internal_note: 'a' }] } };

  it('runs the draft as the role with the user id given, on the server, and shows the rows it returns', async () => {
    const { user, engine } = await openConsole(RULES, withTree(TREE, { 'POST /data/my-app/graphql': { body: rows } }));
    await screen.findByLabelText('Column');

    await user.type(screen.getByLabelText('Test with this user id'), 'u-7');
    await user.click(screen.getByRole('button', { name: 'Test as user' }));

    const call = await waitFor(() => {
      const found = engine.calls.find((entry) => entry.path === '/data/my-app/graphql');
      expect(found).toBeDefined();
      return found!;
    });
    expect(call.headers['X-Excalibase-View-As']).toBe('user');
    expect(call.headers['X-Excalibase-View-As-User']).toBe('u-7');
    expect(JSON.parse(call.body ?? '{}').draftRules).toContain('projectId: my-app');
    expect(await screen.findByText('1 row came back for user.')).toBeVisible();
  });

  it('will not test a rule that is not in the draft yet, because the server tests the draft', async () => {
    const { user } = await openConsole(RULES, withTree());
    await screen.findByLabelText('Column');
    await user.selectOptions(screen.getByLabelText('Column'), 'id');
    await user.type(screen.getByLabelText('Value'), '5');

    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.getByRole('button', { name: 'Test as user' })).toBeDisabled();
    expect(screen.getByText('Apply the rule to the draft first: the test runs the draft.')).toBeVisible();
  });

  it('shows what the server refuses, in its words', async () => {
    const refusal = { status: 422, body: { errors: [{ message: 'tables[0].select.filter: unknown column "nope"' }] } };
    const { user } = await openConsole(RULES, withTree(TREE, { 'POST /data/my-app/graphql': refusal }));
    await screen.findByLabelText('Column');

    await user.click(screen.getByRole('button', { name: 'Test as user' }));

    expect(await screen.findByText(/unknown column "nope"/)).toBeVisible();
  });

  it('asks only for a read: the other parts of a rule cannot be tested by reading', async () => {
    await openConsole('#/permissions/rules%2Fpublic.orders%2Fuser%2Fdelete%2Ffilter', withTree());

    expect(await screen.findByText('Testing reads rows, so it runs for the read rule only.')).toBeVisible();
    expect(screen.queryByRole('button', { name: 'Test as user' })).toBeNull();
  });
});

describe('the row-rule builder on a collection of a document database', () => {
  it('offers no nested group, which the document engine cannot enforce', async () => {
    const collection = {
      schema: 'shop',
      name: 'orders',
      kind: 'table',
      document: true,
      columns: [{ name: 'owner', type: 'string', primaryKey: false, ruleOperators: ['_eq'], ruleInput: 'text' }],
      references: [],
      referencedBy: [],
    };
    const tree = { projectId: 'my-app', tables: [] };
    await openConsole('#/permissions/rules%2Fshop.orders%2Fuser%2Fselect%2Ffilter', withTree(tree, { 'GET /schema': { body: { tables: [collection], functions: [] } } }));

    expect(await screen.findByRole('button', { name: 'Add a test' })).toBeVisible();
    expect(screen.queryByRole('button', { name: 'Add a group' })).toBeNull();
  });
});
