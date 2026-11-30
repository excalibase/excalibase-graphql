// What the REST tab reads from the engine's own OpenAPI document, and the one rule for where a request may go.
const METHODS = ['get', 'post', 'put', 'patch', 'delete'] as const;
const SAFE_SEGMENT = /^[A-Za-z0-9_.~-]+$/;

export interface OperationParameter {
  name: string;
  required: boolean;
  description: string;
}

export interface Operation {
  method: string;
  path: string;
  summary: string;
  parameters: OperationParameter[];
  /** A sample request body, or null for an operation that takes none. */
  body: string | null;
}

type Json = Record<string, unknown>;

const isObject = (value: unknown): value is Json => typeof value === 'object' && value !== null && !Array.isArray(value);

const SAMPLES: Record<string, unknown> = { integer: 0, number: 0, boolean: false, string: '' };

function resolve(node: unknown, components: Json): unknown {
  const ref = isObject(node) && typeof node.$ref === 'string' ? node.$ref : null;
  const prefix = '#/components/schemas/';
  if (ref?.startsWith(prefix)) {
    return (components.schemas as Json | undefined)?.[ref.slice(prefix.length)];
  }
  return node;
}

/** A body to start from: each property of the schema with an empty value of its type. */
export function sampleBody(schema: unknown, components: Json): string {
  const resolved = resolve(schema, components);
  const properties = isObject(resolved) && isObject(resolved.properties) ? resolved.properties : {};
  const sample = Object.fromEntries(
    Object.entries(properties).map(([name, property]) => [name, SAMPLES[isObject(property) ? String(property.type) : ''] ?? null]),
  );
  return JSON.stringify(sample, null, 2);
}

function parametersOf(operation: Json): OperationParameter[] {
  const listed = Array.isArray(operation.parameters) ? operation.parameters : [];
  return listed
    .filter((entry): entry is Json => isObject(entry) && entry.in === 'query' && typeof entry.name === 'string')
    .map((entry) => ({ name: String(entry.name), required: entry.required === true, description: String(entry.description ?? '') }));
}

function bodyOf(operation: Json, components: Json): string | null {
  const request = operation.requestBody;
  if (!isObject(request) || !isObject(request.content)) {
    return null;
  }
  const json = request.content['application/json'];
  return sampleBody(isObject(json) ? json.schema : undefined, components);
}

/** Every operation of the document, path by path, methods in a fixed order. A malformed document has none. */
export function operationsOf(spec: unknown): Operation[] {
  if (!isObject(spec) || !isObject(spec.paths)) {
    return [];
  }
  const components = isObject(spec.components) ? spec.components : {};
  return Object.entries(spec.paths).flatMap(([path, item]) =>
    METHODS.flatMap((method) => {
      const operation = isObject(item) ? item[method] : undefined;
      if (!isObject(operation)) {
        return [];
      }
      return [{ method: method.toUpperCase(), path, summary: String(operation.summary ?? ''), parameters: parametersOf(operation), body: bodyOf(operation, components) }];
    }),
  );
}

/**
 * The path and query of a REST request, as they go after this engine's own data endpoint. A path is a few plain
 * segments and nothing else, so what is sent can only be a table or function of this project, never another address.
 */
export function restTarget(path: string, query: string): string {
  const segments = path.split('/');
  if (segments[0] !== '' || segments.length < 2 || !segments.slice(1).every((segment) => SAFE_SEGMENT.test(segment) && !/^\.+$/.test(segment))) {
    throw new Error('That path cannot be requested here.');
  }
  const text = query.replace(/^\?/, '');
  return text ? `${path}?${text}` : path;
}

/** The query string from the declared parameters (blanks skipped, encoded) and the free filters as typed. */
export function queryOf(values: Record<string, string>, filters: string): string {
  const declared = Object.entries(values)
    .filter(([, value]) => value.trim() !== '')
    .map(([name, value]) => `${encodeURIComponent(name)}=${encodeURIComponent(value.trim())}`);
  const free = filters.trim().replace(/^\?/, '');
  return [...declared, ...(free ? [free] : [])].join('&');
}
