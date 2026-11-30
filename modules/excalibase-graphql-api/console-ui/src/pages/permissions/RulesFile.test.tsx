import { screen, waitFor, within } from '@testing-library/react';
import { parse } from 'yaml';
import { describe, expect, it } from 'vitest';
import { healthy, META, type Call } from '../../test/engine';
import { openConsole } from '../../test/render';

const ORDERS_RULES = '#/permissions/rules%2Fpublic.orders%2Fuser%2Fselect%2Ffilter';
const FILE = { orders: { user: { select: { where: { customer_id: '$user' }, columns: ['id', 'customer_id'] } } } };
const YAML_TEXT = '# orders\norders:\n  user:\n    select: { where: { customer_id: $user }, columns: [id, customer_id] }   # own rows\n';
const JSON_TEXT = `${JSON.stringify(FILE, null, 2)}\n`;

/** An engine serving a rules file as the given text; /parse answers with the tree of whatever text it is sent. */
const serving = (text: string, tree: unknown = FILE, projectId?: string) =>
  healthy({
    'GET /metadata': { body: { ...META, document: text, ...(projectId === undefined ? {} : { projectId }) } },
    'POST /parse': ({ body }) => {
      const sent = body ?? '';
      return { body: { valid: true, tree: sent === text ? tree : sent.trim().startsWith('{') ? JSON.parse(sent) : parse(sent, { version: '1.1' }) } };
    },
    'PUT /metadata': { body: { version: 4, historyRecorded: true, warnings: [] } },
  });

const saved = (calls: Call[]): string => calls.find((call) => call.method === 'PUT')?.body ?? '';

async function applyOwnPublished(user: Awaited<ReturnType<typeof openConsole>>['user']) {
  await screen.findByRole('heading', { name: 'Row rules' });
  await user.click(await screen.findByRole('button', { name: 'Add a test' }));
  await user.selectOptions(screen.getAllByLabelText('Column')[1] as HTMLElement, 'id');
  await user.type(screen.getByLabelText('Value'), '5');
  await user.click(screen.getByRole('button', { name: 'Apply to the draft' }));
  await screen.findByText('1 unsaved change');
}

async function save(user: Awaited<ReturnType<typeof openConsole>>['user']) {
  await user.click(screen.getByRole('button', { name: 'Save and apply' }));
  const dialog = screen.queryByRole('dialog');
  if (dialog) {
    await user.click(within(dialog).getByRole('button', { name: 'Save and apply' }));
  }
}

describe('the row-rule builder on a rules file (format B)', () => {
  it('shows a rule of the file as tests, in words, and as the line the file holds', async () => {
    await openConsole(ORDERS_RULES, serving(YAML_TEXT));

    expect(await screen.findByLabelText('Column')).toHaveValue('customer_id');
    expect(screen.getByLabelText('the signed-in user')).toBeChecked();
    expect(screen.getByText('customer_id is the signed-in user')).toBeVisible();
    expect(screen.getByLabelText('The rule as the file holds it')).toHaveTextContent('where: {"customer_id":{"_eq":"$user"}}');
    expect(screen.getByRole('button', { name: 'Apply to the draft' })).toBeDisabled();
  });

  it('says a rule it cannot show is left as it is, and offers the YAML view', async () => {
    const hard = { orders: { user: { select: { where: { _not: { id: 1 } }, columns: '*' } } } };
    await openConsole(ORDERS_RULES, serving(JSON.stringify(hard), hard));

    expect(await screen.findByText(/uses something the builder does not show/)).toBeVisible();
    expect(screen.getByRole('link', { name: 'Open the YAML view' })).toBeVisible();
    expect(screen.queryByLabelText('Column')).toBeNull();
  });

  it('keeps a YAML file YAML on apply, with its comments, and never writes a tables key', async () => {
    const { user, engine } = await openConsole(ORDERS_RULES, serving(YAML_TEXT));

    await applyOwnPublished(user);
    await save(user);

    await waitFor(() => expect(saved(engine.calls)).not.toBe(''));
    const text = saved(engine.calls);
    expect(text).toContain('# orders');
    expect(text).toContain('# own rows');
    expect(text).not.toContain('tables');
    expect(text.trimStart().startsWith('{')).toBe(false);
    expect(parse(text, { version: '1.1' })).toEqual({
      orders: { user: { select: { where: { _and: [{ customer_id: { _eq: '$user' } }, { id: { _eq: 5 } }] }, columns: ['id', 'customer_id'] } } },
    });
  });

  it('keeps a JSON file JSON on apply', async () => {
    const { user, engine } = await openConsole(ORDERS_RULES, serving(JSON_TEXT));

    await applyOwnPublished(user);
    await save(user);

    await waitFor(() => expect(saved(engine.calls)).not.toBe(''));
    const written = JSON.parse(saved(engine.calls)) as Record<string, unknown>;
    expect(Object.keys(written)).toEqual(['orders']);
    expect(written).toEqual({
      orders: { user: { select: { where: { _and: [{ customer_id: { _eq: '$user' } }, { id: { _eq: 5 } }] }, columns: ['id', 'customer_id'] } } },
    });
  });

  it('shows the grid for the file: each role and what it may do', async () => {
    await openConsole('#/permissions/%40user', serving(YAML_TEXT));

    expect(await screen.findByRole('button', { name: /user can read orders: Some columns|user can read orders: Some rows/ })).toBeVisible();
    expect(screen.getByRole('button', { name: /user can insert orders: None/ })).toBeVisible();
  });

  it('says why a test cannot run when the engine names no project, and offers none', async () => {
    await openConsole(ORDERS_RULES, serving(YAML_TEXT));
    await screen.findByLabelText('Column');

    expect(screen.queryByRole('button', { name: 'Test as user' })).toBeNull();
    expect(screen.getByText(/names no project/)).toBeVisible();
  });

  it('tests as a role on a file that carries no project, with the project the engine names', async () => {
    const rows = { data: { publicOrders: [{ id: 1, customer_id: 7 }] } };
    const routes = { ...serving(YAML_TEXT, FILE, 'my-app'), 'POST /data/my-app/graphql': { body: rows } };
    const { user, engine } = await openConsole(ORDERS_RULES, routes);
    await screen.findByLabelText('Column');

    await user.type(screen.getByLabelText('Test with this user id'), 'u-7');
    await user.click(screen.getByRole('button', { name: 'Test as user' }));

    expect(await screen.findByText('1 row came back for user.')).toBeVisible();
    expect(engine.calls.some((call) => call.path === '/data/my-app/graphql')).toBe(true);
    expect(screen.queryByText(/names no project/)).toBeNull();
  });

  it('shows the grid cell of a role that has all as everything, aggregations included, not as a hand-written rule', async () => {
    const all = { orders: { admin: { all: true } } };
    await openConsole('#/permissions/%40admin', serving(JSON.stringify(all), all));

    const read = await screen.findByRole('button', { name: /admin can read orders: All rows/ });
    expect(read).toHaveAccessibleName(/aggregations included/);
    expect(screen.getByRole('button', { name: /admin can delete orders: All rows/ })).toBeVisible();
    expect(screen.queryByRole('button', { name: /some rows|some columns/i })).toBeNull();
  });

  it('refuses to apply a value the file cannot hold', async () => {
    const { user } = await openConsole(ORDERS_RULES, serving(YAML_TEXT));
    await screen.findByLabelText('Column');
    await user.click(screen.getByRole('button', { name: 'Add a test' }));
    await user.selectOptions(screen.getAllByLabelText('Column')[1] as HTMLElement, 'internal_note');
    await user.type(screen.getByLabelText('Value'), '$5');

    expect(await screen.findByRole('alert')).toHaveTextContent('$5');
    expect(screen.getByRole('button', { name: 'Apply to the draft' })).toBeDisabled();
  });
});
