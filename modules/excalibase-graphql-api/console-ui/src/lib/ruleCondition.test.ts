import { describe, expect, it } from 'vitest';
import { conditionOf, RULE_PARTS, setCondition, type PermissionsDoc } from './docmodel';

const doc: PermissionsDoc = {
  projectId: 'my-app',
  tables: [{ table: 'public.todos', role: 'user', select: { filter: { owner_id: { _eq: 'X-Excalibase-User-Id' } }, columns: '*' } }],
};
const OWN = { owner_id: { _eq: 'X-Excalibase-User-Id' } };

describe('conditionOf', () => {
  it('reads the condition of a part, or undefined when the role does not have that operation', () => {
    expect(conditionOf(doc, 'public.todos', 'user', 'select', 'filter')).toEqual(OWN);
    expect(conditionOf(doc, 'public.todos', 'user', 'delete', 'filter')).toBeUndefined();
    expect(conditionOf(doc, 'public.todos', 'admin', 'select', 'filter')).toBeUndefined();
  });
});

describe('setCondition', () => {
  it('replaces a condition and leaves the rest of the document alone', () => {
    const next = setCondition(doc, 'public.todos', 'user', 'select', 'filter', { done: { _eq: false } });

    expect(next.tables?.[0]).toEqual({ table: 'public.todos', role: 'user', select: { filter: { done: { _eq: false } }, columns: '*' } });
    expect(next.projectId).toBe('my-app');
  });

  it('never changes the document it was given', () => {
    const before = JSON.stringify(doc);

    setCondition(doc, 'public.todos', 'user', 'select', 'filter', {});

    expect(JSON.stringify(doc)).toBe(before);
  });

  it('gives a role that lacked the operation its plain form with the new condition', () => {
    const next = setCondition(doc, 'public.todos', 'user', 'delete', 'filter', OWN);

    expect(next.tables?.[0]?.delete).toEqual({ filter: OWN });
  });

  it('adds the rule of a role the table had none for', () => {
    const next = setCondition(doc, 'public.todos', 'editor', 'update', 'check', OWN);

    expect(next.tables?.[1]).toEqual({ table: 'public.todos', role: 'editor', update: { filter: {}, check: OWN, columns: '*' } });
  });
});

describe('RULE_PARTS', () => {
  it('lists the five places a row rule lives, each with words', () => {
    expect(RULE_PARTS.map((part) => `${part.operation}.${part.part}`)).toEqual([
      'select.filter',
      'insert.check',
      'update.filter',
      'update.check',
      'delete.filter',
    ]);
    expect(RULE_PARTS.every((part) => part.label.length > 10)).toBe(true);
  });
});
