import { addTo, changeItem, choicesFor, CHOICE_TEXT, emptyGroup, newTest, setMode, type Choice, type ColumnInfo, type Group, type Item, type Test } from '../../lib/ruleBuilder';

interface Props {
  group: Group;
  columns: ColumnInfo[];
  /** The group's own label: the top group and a nested one are told apart for people who navigate by label. */
  label: string;
  onChange: (change: (tree: Group) => Group) => void;
  nested?: boolean;
  /** A document database enforces one flat group of tests, so no group can be added inside another. */
  flat?: boolean;
}

const USER_CHOICES: Choice[] = ['eq', 'neq'];
const NO_VALUE: Choice[] = ['empty', 'filled'];
const PLACEHOLDERS: Partial<Record<Choice, string>> = { in: 'a, b, c', nin: 'a, b, c', like: 'a%' };

function TestRow({ test, columns, onChange }: { test: Test; columns: ColumnInfo[]; onChange: Props['onChange'] }) {
  const info = columns.find((column) => column.name === test.column);
  const choices = info ? choicesFor(info.operators) : [];
  const update = (patch: Partial<Test>) => onChange((tree) => changeItem(tree, test.id, (item) => ({ ...(item as Test), ...patch })));
  const pickColumn = (name: string) => {
    const next = columns.find((column) => column.name === name);
    update({ column: name, choice: next && choicesFor(next.operators).includes(test.choice) ? test.choice : 'eq', value: '', user: false });
  };
  const hasValue = !NO_VALUE.includes(test.choice) && !test.user;
  return (
    <li className="rule-test">
      <select className="select" aria-label="Column" value={test.column} onChange={(event) => pickColumn(event.target.value)}>
        <option value="">Pick a column</option>
        {columns
          .filter((column) => column.operators.length > 0)
          .map((column) => (
            <option key={column.name} value={column.name}>
              {column.name}
            </option>
          ))}
      </select>
      <select className="select" aria-label="Comparison" value={test.choice} disabled={!info} onChange={(event) => update({ choice: event.target.value as Choice, user: false })}>
        {(choices.length > 0 ? choices : (['eq'] as Choice[])).map((choice) => (
          <option key={choice} value={choice}>
            {CHOICE_TEXT[choice]}
          </option>
        ))}
      </select>
      {hasValue ? <ValueInput test={test} info={info} onChange={update} /> : null}
      {USER_CHOICES.includes(test.choice) ? (
        <label className="check">
          <input type="checkbox" checked={test.user} onChange={(event) => update({ user: event.target.checked, value: '' })} />
          the signed-in user
        </label>
      ) : null}
      <button type="button" className="btn quiet" aria-label="Remove this test" onClick={() => onChange((tree) => changeItem(tree, test.id, () => null))}>
        Remove
      </button>
    </li>
  );
}

function ValueInput({ test, info, onChange }: { test: Test; info: ColumnInfo | undefined; onChange: (patch: Partial<Test>) => void }) {
  if (info?.input === 'boolean') {
    return (
      <select className="select" aria-label="Value" value={test.value} onChange={(event) => onChange({ value: event.target.value })}>
        <option value="">Pick true or false</option>
        <option value="true">true</option>
        <option value="false">false</option>
      </select>
    );
  }
  return (
    <input
      className="input"
      aria-label="Value"
      inputMode={info?.input === 'number' ? 'decimal' : undefined}
      placeholder={PLACEHOLDERS[test.choice] ?? (info?.input === 'number' ? 'a number' : 'a value')}
      value={test.value}
      onChange={(event) => onChange({ value: event.target.value })}
    />
  );
}

function Items({ items, columns, onChange }: { items: Item[]; columns: ColumnInfo[]; onChange: Props['onChange'] }) {
  return (
    <ul className="rule-items">
      {items.map((item) =>
        item.kind === 'test' ? (
          <TestRow key={item.id} test={item} columns={columns} onChange={onChange} />
        ) : (
          <li key={item.id}>
            <GroupEditor group={item} columns={columns} label="This group needs" onChange={onChange} nested />
          </li>
        ),
      )}
    </ul>
  );
}

/** One group of tests: all of them or any of them, with its tests and the groups inside it. */
export function GroupEditor({ group, columns, label, onChange, nested = false, flat = false }: Props) {
  const remove = () => onChange((tree) => changeItem(tree, group.id, () => null));
  return (
    <div className={nested ? 'rule-group nested' : 'rule-group'}>
      <div className="row">
        <label className="label" htmlFor={`mode-${group.id}`}>
          {label}
        </label>
        <select
          id={`mode-${group.id}`}
          className="select"
          value={group.mode}
          onChange={(event) => onChange((tree) => setMode(tree, group.id, event.target.value as Group['mode']))}
        >
          <option value="and">all of these to be true</option>
          <option value="or">any one of these to be true</option>
        </select>
        {nested ? (
          <button type="button" className="btn quiet" onClick={remove}>
            Remove this group
          </button>
        ) : null}
      </div>
      <Items items={group.items} columns={columns} onChange={onChange} />
      <div className="actions">
        <button type="button" className="btn" onClick={() => onChange((tree) => addTo(tree, group.id, newTest()))}>
          Add a test
        </button>
        {flat ? null : (
          <button type="button" className="btn" onClick={() => onChange((tree) => addTo(tree, group.id, emptyGroup('or')))}>
            Add a group
          </button>
        )}
      </div>
    </div>
  );
}
