/** The value that means "no role": the viewer is service. */
export const SERVICE = '';

interface Props {
  roles: Array<{ name: string }>;
  value: string;
  onChange: (role: string) => void;
}

export function ViewAsSelect({ roles, value, onChange }: Props) {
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
    </>
  );
}
