import { screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { USER_VARIABLE } from '../../lib/ruleBuilder';
import { healthy, META } from '../../test/engine';
import { openConsole } from '../../test/render';

const TREE = { projectId: 'my-app', tables: [{ table: 'public.orders', role: 'user', select: { filter: {}, columns: ['id', 'customer_id'] } }] };
const withTree = (tree: unknown = TREE, more = {}) => healthy({ 'POST /parse': { body: { valid: true, tree } }, ...more });
const operation = async (name: string) => within(await screen.findByRole('region', { name }));

describe('the table screen', () => {
  it('opens by default and says in plain words what the role can do with each action', async () => {
    await openConsole('#/permissions', withTree());

    expect(await screen.findByRole('heading', { name: 'Who can do what with orders' })).toBeVisible();
    const read = await operation('Read');
    expect(read.getByText('user can read every row')).toBeVisible();
    expect((await operation('Add')).getByText('user cannot add rows')).toBeVisible();
    expect((await operation('Remove')).getByText('user cannot remove rows')).toBeVisible();
  });

  it('shows the columns a read opens as checkboxes, ticked for the open ones only', async () => {
    await openConsole('#/permissions', withTree());
    const read = await operation('Read');

    expect(await read.findByRole('checkbox', { name: 'id' })).toBeChecked();
    expect(read.getByRole('checkbox', { name: 'customer_id' })).toBeChecked();
    expect(read.getByRole('checkbox', { name: 'internal_note' })).not.toBeChecked();
  });

  it('opens a column with one click, counts it as one unsaved change and says all columns once every box is ticked', async () => {
    const { user } = await openConsole('#/permissions', withTree());
    const read = await operation('Read');

    await user.click(await read.findByRole('checkbox', { name: 'internal_note' }));

    expect(await screen.findByText('1 unsaved change')).toBeVisible();
    expect(read.getByText('Columns: all')).toBeVisible();
    await user.click(read.getByRole('checkbox', { name: 'id' }));
    expect(read.getByText('Columns: customer_id, internal_note')).toBeVisible();
  });

  it('keeps the last open column and says why', async () => {
    const one = { tables: [{ table: 'public.orders', role: 'user', select: { filter: {}, columns: ['id'] } }] };
    const { user } = await openConsole('#/permissions', withTree(one));
    const read = await operation('Read');

    await user.click(await read.findByRole('checkbox', { name: 'id' }));

    expect(await screen.findByRole('alert')).toHaveTextContent('Keep at least one column');
    expect(read.getByRole('checkbox', { name: 'id' })).toBeChecked();
    expect(screen.queryByText(/unsaved change/)).toBeNull();
  });

  it('offers five templates and applies own rows only to every action, naming the owner column', async () => {
    const { user } = await openConsole('#/permissions', withTree());
    await screen.findByRole('heading', { name: 'Who can do what with orders' });
    expect(screen.getAllByRole('button', { name: /^Use / })).toHaveLength(5);

    expect(await screen.findByLabelText('Owner column')).toHaveValue('customer_id');
    await user.click(screen.getByRole('button', { name: 'Use Own rows only' }));

    expect(await screen.findByText('1 unsaved change')).toBeVisible();
    const own = 'user can read rows where customer_id is the signed-in user';
    expect((await operation('Read')).getByText(own)).toBeVisible();
    expect((await operation('Add')).getByText('user can add rows where customer_id is the signed-in user')).toBeVisible();
    expect((await operation('Change')).getByText('user can change rows where customer_id is the signed-in user')).toBeVisible();
    expect((await operation('Remove')).getByText('user can remove rows where customer_id is the signed-in user')).toBeVisible();
  });

  it('will not apply an own-rows template without an owner column', async () => {
    const { user } = await openConsole('#/permissions', withTree());
    await user.selectOptions(await screen.findByLabelText('Owner column'), '');

    await user.click(screen.getByRole('button', { name: 'Use Own rows only' }));

    expect(await screen.findByRole('alert')).toHaveTextContent('Pick the column that holds the owner of each row.');
    expect(screen.queryByText(/unsaved change/)).toBeNull();
  });

  it('applies no access, taking every action away', async () => {
    const { user } = await openConsole('#/permissions', withTree());

    await user.click(await screen.findByRole('button', { name: 'Use No access' }));

    expect((await operation('Read')).getByText('user cannot read rows')).toBeVisible();
  });

  it('leaves a rule written by hand as it is and says so', async () => {
    const hand = { tables: [{ table: 'public.orders', role: 'user', select: { filter: { _not: { id: { _eq: 1 } } }, columns: '*' } }] };
    await openConsole('#/permissions', withTree(hand));

    const read = await operation('Read');
    expect(await read.findByText(/user can read the rows a custom rule picks \(see Advanced\)/)).toBeVisible();
    expect(screen.queryByText(/unsaved change/)).toBeNull();
  });

  it('keeps YAML and History behind Advanced, and opens them when they are the page', async () => {
    const { user } = await openConsole('#/permissions', withTree());
    await screen.findByRole('heading', { name: 'Who can do what with orders' });
    expect(screen.queryByRole('link', { name: 'YAML' })).toBeNull();
    expect(screen.queryByRole('link', { name: 'History' })).toBeNull();

    await user.click(screen.getByRole('button', { name: 'Advanced' }));

    expect(screen.getByRole('link', { name: 'YAML' })).toBeVisible();
    expect(screen.getByRole('link', { name: 'History' })).toBeVisible();
  });

  it('shows the Advanced views already open on the YAML page', async () => {
    await openConsole('#/permissions/yaml', withTree());

    expect(await screen.findByRole('link', { name: 'History' })).toBeVisible();
    expect(screen.getByRole('button', { name: 'Advanced' })).toHaveAttribute('aria-expanded', 'true');
  });

  it('turns every template off on a source that cannot be saved to', async () => {
    await openConsole('#/permissions', withTree(TREE, { 'GET /metadata': { body: { ...META, writable: false } } }));

    for (const button of await screen.findAllByRole('button', { name: /^Use / })) {
      expect(button).toBeDisabled();
    }
  });

  it('writes the template into the draft in the owner variable the engine fills', async () => {
    const { user } = await openConsole('#/permissions', withTree());
    await user.click(await screen.findByRole('button', { name: 'Use Own rows only' }));
    window.location.hash = '#/permissions/rules%2Fpublic.orders%2Fuser%2Fselect%2Ffilter';

    expect(await screen.findByLabelText('The rule as the file holds it')).toHaveTextContent(`"customer_id":{"_eq":"${USER_VARIABLE}"}`);
  });
});
