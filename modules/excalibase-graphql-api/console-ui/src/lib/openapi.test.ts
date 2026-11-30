import { describe, expect, it } from 'vitest';
import { operationsOf, queryOf, restTarget, sampleBody } from './openapi';

const SPEC = {
  openapi: '3.0.3',
  servers: [{ url: '/{projectId}/api/v1' }],
  paths: {
    '/orders': {
      get: { summary: 'List orders', parameters: [{ name: 'select', in: 'query', required: false, description: 'Columns' }] },
      post: { summary: 'Create orders', requestBody: { content: { 'application/json': { schema: { $ref: '#/components/schemas/Orders' } } } } },
      delete: { summary: 'Delete orders' },
    },
  },
  components: { schemas: { Orders: { type: 'object', properties: { id: { type: 'integer' }, owner: { type: 'string' }, paid: { type: 'boolean' } } } } },
};

describe('operationsOf', () => {
  it('lists one operation per method of each path, in a fixed method order', () => {
    const operations = operationsOf(SPEC);

    expect(operations.map((operation) => `${operation.method} ${operation.path}`)).toEqual(['GET /orders', 'POST /orders', 'DELETE /orders']);
    expect(operations[0]?.parameters).toEqual([{ name: 'select', required: false, description: 'Columns' }]);
    expect(operations[0]?.summary).toBe('List orders');
  });

  it('marks the operations that take a body, with a sample built from the schema', () => {
    const [, post, remove] = operationsOf(SPEC);

    expect(post?.body).toBe('{\n  "id": 0,\n  "owner": "",\n  "paid": false\n}');
    expect(remove?.body).toBeNull();
  });

  it('keeps only header-free query parameters and ignores what is not an operation', () => {
    const operations = operationsOf({ paths: { '/x': { parameters: [], get: { parameters: [{ name: 'h', in: 'header' }, { name: 'q', in: 'query' }] }, trace: {} } } });

    expect(operations).toHaveLength(1);
    expect(operations[0]?.parameters.map((parameter) => parameter.name)).toEqual(['q']);
  });

  it.each([null, 'text', 42, {}, { paths: 3 }, { paths: { '/x': null } }])('answers nothing for a document that is %j', (spec) => {
    expect(operationsOf(spec)).toEqual([]);
  });
});

describe('sampleBody', () => {
  it('is an empty object when the schema is unknown', () => {
    expect(sampleBody(undefined, {})).toBe('{}');
    expect(sampleBody({ $ref: '#/components/schemas/Missing' }, {})).toBe('{}');
  });
});

describe('restTarget', () => {
  it.each(['/orders', '/rpc/my_fn', '/order-items.v2'])('accepts the path %s', (path) => {
    expect(restTarget(path, '')).toBe(path);
  });

  it('appends the query string behind one question mark', () => {
    expect(restTarget('/orders', 'select=id')).toBe('/orders?select=id');
    expect(restTarget('/orders', '?select=id')).toBe('/orders?select=id');
  });

  it.each(['orders', '//evil', '/a/../b', '/a//b', '/a b', '/a?x=1', '/a#f', '/a\\b', 'x:y', '/%2e%2e/x', ''])('refuses the path %j, so no other address can be reached', (path) => {
    expect(() => restTarget(path, '')).toThrow();
  });
});

describe('queryOf', () => {
  it('joins the declared values and the free filters, skipping blanks, encoded', () => {
    expect(queryOf({ select: 'id,owner', limit: '', order: ' ' }, 'owner=eq.ann&amount=gt.5')).toBe('select=id%2Cowner&owner=eq.ann&amount=gt.5');
  });

  it('is empty with nothing to say', () => {
    expect(queryOf({}, '  ')).toBe('');
  });
});
