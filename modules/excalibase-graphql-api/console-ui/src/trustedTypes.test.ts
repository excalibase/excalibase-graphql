import { describe, expect, it, vi } from 'vitest';
import { installTrustedTypes, sanitizeMarkup } from './trustedTypes';

describe('sanitizeMarkup', () => {
  it.each([
    '<p>An <em>id</em> and <strong>name</strong></p>\n',
    '<p>See <a href="https://example.test/docs" title="the docs">docs</a></p>',
    '<pre><code class="language-graphql">{ a }\n</code></pre>',
    '<ul>\n<li>one</li>\n<li>two &amp; &lt;three&gt;</li>\n</ul>',
    '',
  ])('keeps what the markdown renderer writes: %j', (html) => {
    expect(sanitizeMarkup(html)).toBe(html);
  });

  it.each([
    '<script>alert(1)</script>',
    '<img src="x" onerror="alert(1)">',
    '<p onclick="alert(1)">x</p>',
    '<a href="javascript:alert(1)">x</a>',
    '<a href=" javascript:alert(1)">x</a>',
    '<a href="data:text/html,x">x</a>',
    '<iframe src="x"></iframe>',
    '<p>unclosed <',
    '<p style="color:red">x</p>',
    '<svg><p>x</p></svg>',
  ])('turns anything else into text: %j', (html) => {
    const out = sanitizeMarkup(html);

    expect(out).not.toMatch(/[<>]/);
    expect(out).toContain('&lt;');
  });
});

describe('installTrustedTypes', () => {
  it('registers the default policy with the sanitizer, and nothing for scripts', () => {
    const createPolicy = vi.fn();

    installTrustedTypes({ trustedTypes: { createPolicy } } as unknown as Window);

    expect(createPolicy).toHaveBeenCalledOnce();
    const [name, rules] = createPolicy.mock.calls[0] as [string, Record<string, unknown>];
    expect(name).toBe('default');
    expect(Object.keys(rules)).toEqual(['createHTML']);
    expect((rules.createHTML as (html: string) => string)('<script>x</script>')).not.toContain('<');
  });

  it('does nothing in a browser without Trusted Types', () => {
    expect(() => installTrustedTypes({} as Window)).not.toThrow();
  });
});
