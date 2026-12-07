import { useEffect, useState, type FormEvent } from 'react';

/** The value that means "no role": the viewer is service. */
export const SERVICE = '';

interface Props {
  roles: Array<{ name: string }>;
  value: string;
  onChange: (role: string) => void;
  /** The user id a rule's signed-in user stands for while viewing as a role; empty sends none. */
  userId?: string;
  onUserIdChange?: (userId: string) => void;
}

export function ViewAsSelect({ roles, value, onChange, userId = '', onUserIdChange }: Props) {
  return (
    <>
      <label htmlFor="view-as">View as</label>
      <select id="view-as" className="input" value={value} onChange={(event) => onChange(event.target.value)}>
        <option value={SERVICE}>Service (full access)</option>
        {roles.map((role) => (
          <option key={role.name} value={role.name}>
            {role.name}
          </option>
        ))}
      </select>
      {value !== SERVICE && onUserIdChange ? <UserIdField userId={userId} onChange={onUserIdChange} /> : null}
    </>
  );
}

/** Typed freely, sent on Enter or when the field is left, so each key press does not ask the engine again. */
function UserIdField({ userId, onChange }: { userId: string; onChange: (userId: string) => void }) {
  const [typed, setTyped] = useState(userId);
  useEffect(() => setTyped(userId), [userId]);

  function commit(event?: FormEvent) {
    event?.preventDefault();
    const next = typed.trim();
    if (next !== userId) {
      onChange(next);
    }
  }

  return (
    <form className="view-as-user" onSubmit={commit}>
      <label htmlFor="view-as-user">User id</label>
      <input
        id="view-as-user"
        className="input"
        value={typed}
        maxLength={128}
        placeholder="optional"
        title="The id a rule on the signed-in user compares with. Leave empty to view as the role alone."
        onChange={(event) => setTyped(event.target.value)}
        onBlur={() => commit()}
      />
    </form>
  );
}

/** The banner text for a view as a role, naming the user id when one is given. */
export function viewingAs(role: string, userId: string): string {
  return userId ? `Viewing as ${role} with user id ${userId}.` : `Viewing as ${role}.`;
}
