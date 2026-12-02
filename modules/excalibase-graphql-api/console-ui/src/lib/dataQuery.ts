// Builds the GraphQL the data browser sends. Every value goes through `literal`, which writes a number, a boolean or a
// quoted string and refuses anything else, so what a person types can never become part of the query's structure.
import type { SchemaTable } from '../api';

export const OPERATORS = ['eq', 'neq', 'gt', 'gte', 'lt', 'lte', 'contains', 'startsWith', 'isNull', 'isNotNull'] as const;
export type Operator = (typeof OPERATORS)[number];

export interface Filter {
  column: string;
  op: Operator;
  value: string;
}

export interface Page {
  limit: number;
  offset: number;
}

export type Literal = { ok: true; text: string } | { ok: false; problem: string };

const NUMBER = /^-?\d+(\.\d+)?$/;
const NUMERIC_TYPES = new Set(['int', 'int2', 'int4', 'int8', 'smallint', 'integer', 'bigint', 'numeric', 'decimal', 'float4', 'float8', 'real', 'double precision']);
const BOOLEAN_TYPES = new Set(['bool', 'boolean']);

/** The comparisons a document database's `where` takes; it has no pattern or not-null ones. */
const DOCUMENT_OPERATORS: readonly Operator[] = ['eq', 'neq', 'gt', 'gte', 'lt', 'lte', 'isNull'];

const RULE_OPERATOR_FILTERS: Record<string, Operator> = { _eq: 'eq', _neq: 'neq', _gt: 'gt', _gte: 'gte', _lt: 'lt', _lte: 'lte', _is_null: 'isNull' };

/** A collection's field takes only the comparisons the engine declared for its type; other tables take the full list. */
export const operatorsFor = (table: Pick<SchemaTable, 'document' | 'columns'>, column?: string): readonly Operator[] => {
  if (!table.document) {
    return OPERATORS;
  }
  const declared = table.columns.find((entry) => entry.name === column)?.ruleOperators;
  return declared === undefined ? DOCUMENT_OPERATORS : DOCUMENT_OPERATORS.filter((op) => declared.some((rule) => RULE_OPERATOR_FILTERS[rule] === op));
};

const NAME = /^[_A-Za-z][_0-9A-Za-z]*$/;

/** A table, schema or column name goes into the query as written, so it must be a GraphQL name and nothing else. */
function identifier(name: string): string {
  if (!NAME.test(name)) {
    throw new Error(`"${name}" is not a valid name.`);
  }
  return name;
}

const capitalize = (name: string): string => name.replace(/(?:^|_)([a-zA-Z0-9])/g, (_match, letter: string) => letter.toUpperCase());
const lowerCamel = (name: string): string => {
  const pascal = capitalize(name);
  return pascal.charAt(0).toLowerCase() + pascal.slice(1);
};

/** The root field of a table: the schema in lower camel case, then the table in Pascal case. */
export const fieldName = (table: Pick<SchemaTable, 'schema' | 'name' | 'document'>): string =>
  table.document ? identifier(table.name) : lowerCamel(identifier(table.schema)) + capitalize(identifier(table.name));
const pascalFirst = (name: string): string => name.charAt(0).toUpperCase() + name.slice(1);
const typeName = (table: Pick<SchemaTable, 'schema' | 'name' | 'document'>): string =>
  table.document ? pascalFirst(identifier(table.name)) : capitalize(identifier(table.schema)) + capitalize(identifier(table.name));

export function literal(type: string, text: string): Literal {
  const kind = type.toLowerCase();
  if (NUMERIC_TYPES.has(kind)) {
    return NUMBER.test(text) ? { ok: true, text } : { ok: false, problem: 'Enter a number.' };
  }
  if (BOOLEAN_TYPES.has(kind)) {
    return text === 'true' || text === 'false' ? { ok: true, text } : { ok: false, problem: 'Enter true or false.' };
  }
  return { ok: true, text: JSON.stringify(text) };
}

function typeOf(table: SchemaTable, column: string): string {
  return table.columns.find((entry) => entry.name === column)?.type ?? 'text';
}

function value(table: SchemaTable, column: string, text: string | null): string {
  if (text === null) {
    return 'null';
  }
  const written = literal(typeOf(table, column), text);
  if (!written.ok) {
    throw new Error(written.problem);
  }
  return written.text;
}

function operand(table: SchemaTable, filter: Filter): string {
  if (filter.op === 'isNull' || filter.op === 'isNotNull') {
    return 'true';
  }
  return value(table, filter.column, filter.value);
}

function whereOf(table: SchemaTable, filters: Filter[]): string {
  const byColumn = new Map<string, string[]>();
  for (const filter of filters) {
    byColumn.set(identifier(filter.column), [...(byColumn.get(filter.column) ?? []), `${filter.op}: ${operand(table, filter)}`]);
  }
  return `{${[...byColumn].map(([column, operators]) => `${column}: {${operators.join(', ')}}`).join(', ')}}`;
}

const objectOf = (table: SchemaTable, values: Record<string, string | null>): string =>
  `{${Object.entries(values).map(([column, text]) => `${identifier(column)}: ${value(table, column, text)}`).join(', ')}}`;

export function selectQuery(table: SchemaTable, columns: string[], filters: Filter[], page: Page): string {
  const args = [...(filters.length > 0 ? [`where: ${whereOf(table, filters)}`] : []), `limit: ${page.limit}`, `offset: ${page.offset}`];
  return `{ ${fieldName(table)}(${args.join(', ')}) { ${columns.map(identifier).join(' ')} } }`;
}

export const createMutation = (table: SchemaTable, values: Record<string, string | null>, returning: string[]): string =>
  `mutation { create${typeName(table)}(input: ${objectOf(table, values)}) { ${returning.map(identifier).join(' ')} } }`;

const idArgument = (key: Record<string, string>): string => `id: ${JSON.stringify(key.id)}`;

export const updateMutation = (
  table: SchemaTable,
  key: Record<string, string>,
  values: Record<string, string | null>,
  returning: string[],
): string =>
  table.document
    ? `mutation { update${typeName(table)}(${idArgument(key)}, input: ${objectOf(table, values)}) { ${returning.map(identifier).join(' ')} } }`
    : `mutation { update${typeName(table)}(input: ${objectOf(table, { ...key, ...values })}) { ${returning.map(identifier).join(' ')} } }`;

export const deleteMutation = (table: SchemaTable, key: Record<string, string>, returning: string[]): string =>
  table.document
    ? `mutation { delete${typeName(table)}(${idArgument(key)}) { ${returning.map(identifier).join(' ')} } }`
    : `mutation { delete${typeName(table)}(input: ${objectOf(table, key)}) { ${returning.map(identifier).join(' ')} } }`;
