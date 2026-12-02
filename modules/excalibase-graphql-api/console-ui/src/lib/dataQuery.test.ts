import { describe, expect, it } from 'vitest';
import type { SchemaTable } from '../api';
import { createMutation, deleteMutation, fieldName, literal, operatorsFor, selectQuery, updateMutation } from './dataQuery';

const ORDERS: SchemaTable = {
  schema: 'public',
  name: 'order_items',
  kind: 'table',
  columns: [
    { name: 'id', type: 'int8', primaryKey: true },
    { name: 'sku', type: 'text', primaryKey: false },
    { name: 'paid', type: 'bool', primaryKey: false },
  ],
};

describe('names the engine gives a table', () => {
  it('prefixes the schema and camel-cases the table', () => {
    expect(fieldName(ORDERS)).toBe('publicOrderItems');
  });
});

describe('literal', () => {
  it('writes numbers bare, booleans bare, and text quoted and escaped', () => {
    expect(literal('int8', '42')).toEqual({ ok: true, text: '42' });
    expect(literal('numeric', '-1.5')).toEqual({ ok: true, text: '-1.5' });
    expect(literal('bool', 'true')).toEqual({ ok: true, text: 'true' });
    expect(literal('text', 'say "hi"\n')).toEqual({ ok: true, text: '"say \\"hi\\"\\n"' });
  });

  it('refuses text that is not a number for a numeric column, and never splices it into the query', () => {
    expect(literal('int4', '1) { id } }')).toEqual({ ok: false, problem: 'Enter a number.' });
    expect(literal('bool', 'maybe')).toEqual({ ok: false, problem: 'Enter true or false.' });
  });
});

describe('selectQuery', () => {
  it('selects the given columns with a page', () => {
    expect(selectQuery(ORDERS, ['id', 'sku'], [], { limit: 25, offset: 50 })).toBe(
      '{ publicOrderItems(limit: 25, offset: 50) { id sku } }',
    );
  });

  it('merges filters on one column and leaves the value out of the query structure', () => {
    const query = selectQuery(ORDERS, ['id'], [
      { column: 'id', op: 'gte', value: '10' },
      { column: 'id', op: 'lt', value: '20' },
      { column: 'sku', op: 'contains', value: 'a"b' },
      { column: 'paid', op: 'isNull', value: '' },
    ], { limit: 5, offset: 0 });

    expect(query).toBe('{ publicOrderItems(where: {id: {gte: 10, lt: 20}, sku: {contains: "a\\"b"}, paid: {isNull: true}}, limit: 5, offset: 0) { id } }');
  });

  it('throws for a filter value that does not fit its column', () => {
    expect(() => selectQuery(ORDERS, ['id'], [{ column: 'id', op: 'eq', value: 'x' }], { limit: 1, offset: 0 })).toThrow('Enter a number.');
  });
});

describe('writes', () => {
  it('creates from the given values', () => {
    expect(createMutation(ORDERS, { sku: 'a', paid: 'false' }, ['id'])).toBe(
      'mutation { createPublicOrderItems(input: {sku: "a", paid: false}) { id } }',
    );
  });

  it('updates by primary key, and sets a column to null on request', () => {
    expect(updateMutation(ORDERS, { id: '7' }, { sku: 'b', paid: null }, ['id'])).toBe(
      'mutation { updatePublicOrderItems(input: {id: 7, sku: "b", paid: null}) { id } }',
    );
  });

  it('deletes by primary key', () => {
    expect(deleteMutation(ORDERS, { id: '7' }, ['id'])).toBe('mutation { deletePublicOrderItems(input: {id: 7}) { id } }');
  });
});

describe('identifiers', () => {
  const hostile = (name: string): SchemaTable => ({ ...ORDERS, columns: [{ name, type: 'text', primaryKey: true }] });

  it('refuses a column name that is not a GraphQL name, in every query', () => {
    const bad = hostile('id) { x } #');

    expect(() => selectQuery(bad, ['id) { x } #'], [], { limit: 1, offset: 0 })).toThrow('not a valid name');
    expect(() => selectQuery(ORDERS, ['id'], [{ column: 'a b', op: 'isNull', value: '' }], { limit: 1, offset: 0 })).toThrow('not a valid name');
    expect(() => createMutation(bad, { 'id) { x } #': 'v' }, ['id'])).toThrow('not a valid name');
    expect(() => updateMutation(ORDERS, { 'a-b': '1' }, {}, ['id'])).toThrow('not a valid name');
    expect(() => deleteMutation(ORDERS, { id: '1' }, ['id }'])).toThrow('not a valid name');
  });

  it('refuses a table or schema name that is not a GraphQL name', () => {
    expect(() => fieldName({ schema: 'public', name: 'o rders' })).toThrow('not a valid name');
    expect(() => fieldName({ schema: 'pub"lic', name: 'orders' })).toThrow('not a valid name');
    expect(() => selectQuery({ ...ORDERS, name: 'x) { y' }, ['id'], [], { limit: 1, offset: 0 })).toThrow('not a valid name');
  });

  it('accepts names with underscores and digits', () => {
    expect(fieldName({ schema: '_app1', name: 'order_2' })).toBe('app1Order2');
  });
});

describe('a collection of a document database', () => {
  const ORDERS_COLLECTION: SchemaTable = {
    schema: 'shop',
    name: 'orders',
    kind: 'table',
    document: true,
    columns: [
      { name: 'id', type: 'objectid', primaryKey: true, ruleOperators: ['_eq', '_neq', '_is_null'] },
      { name: 'total', type: 'int4', primaryKey: false, ruleOperators: ['_eq', '_gt', '_lte'] },
    ],
  };

  it('is a root field by its own name, with no schema in front', () => {
    expect(fieldName(ORDERS_COLLECTION)).toBe('orders');
    expect(selectQuery(ORDERS_COLLECTION, ['id', 'total'], [], { limit: 25, offset: 0 })).toBe(
      '{ orders(limit: 25, offset: 0) { id total } }',
    );
  });

  it('is changed by id: the id is its own argument, never part of the input', () => {
    expect(createMutation(ORDERS_COLLECTION, { total: '5' }, ['id'])).toBe('mutation { createOrders(input: {total: 5}) { id } }');
    expect(updateMutation(ORDERS_COLLECTION, { id: 'a1' }, { total: '6' }, ['id'])).toBe(
      'mutation { updateOrders(id: "a1", input: {total: 6}) { id } }',
    );
    expect(deleteMutation(ORDERS_COLLECTION, { id: 'a1' }, ['id'])).toBe('mutation { deleteOrders(id: "a1") { id } }');
  });

  it('offers only the comparisons the document engine has', () => {
    expect(operatorsFor(ORDERS_COLLECTION, 'id')).toEqual(['eq', 'neq', 'isNull']);
    expect(operatorsFor(ORDERS_COLLECTION, 'total')).toEqual(['eq', 'gt', 'lte']);
    expect(operatorsFor(ORDERS)).toContain('contains');
  });
});
