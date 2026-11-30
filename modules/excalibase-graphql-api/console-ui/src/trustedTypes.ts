// The console's policy forbids turning a string into markup unless a Trusted Types policy says so. GraphiQL shows
// descriptions as markdown (documentation, completion, hover) rendered by markdown-it with raw HTML off, then assigns
// the result as markup. This is the one policy that lets exactly that through: the text a markdown renderer writes,
// from a short list of tags and attributes. Anything else becomes plain text, so a description cannot bring in a
// script, an event handler or a link to code. There is no policy for scripts and none for script addresses.

const TAGS = new Set([
  'p', 'br', 'hr', 'em', 'strong', 'del', 's', 'code', 'pre', 'blockquote', 'ul', 'ol', 'li', 'a',
  'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'table', 'thead', 'tbody', 'tr', 'th', 'td',
]);
const TAG = /<(\/?)([a-z][a-z0-9]*)((?:\s+[a-z]+="[^"<>]*")*)\s*(\/?)>/g;
const ATTRIBUTE = /\s+([a-z]+)="([^"<>]*)"/g;
const SAFE_LINK = /^(https?:|mailto:|#|\/(?!\/))/;
const SAFE_CLASS = /^[\w -]*$/;

function allowedAttribute(tag: string, name: string, value: string): boolean {
  if (tag === 'a') {
    return name === 'title' || (name === 'href' && SAFE_LINK.test(value));
  }
  return (name === 'class' && tag === 'code' && SAFE_CLASS.test(value)) || (name === 'align' && /^(left|right|center)$/.test(value));
}

function allowedTag(tag: string, attributes: string): boolean {
  if (!TAGS.has(tag)) {
    return false;
  }
  return [...attributes.matchAll(ATTRIBUTE)].every((match) => allowedAttribute(tag, match[1] ?? '', match[2] ?? ''));
}

const escapeText = (text: string): string =>
  text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;').replaceAll("'", '&#39;');

/** The markup unchanged when it is only what a markdown renderer writes; otherwise the same text, shown as text. */
export function sanitizeMarkup(markup: string): string {
  let clean = true;
  const text = markup.replace(TAG, (_whole, _close: string, tag: string, attributes: string) => {
    clean &&= allowedTag(tag, attributes);
    return '';
  });
  return clean && !/[<>]/.test(text) ? markup : escapeText(markup);
}

interface PolicyFactory {
  createPolicy(name: string, rules: { createHTML: (markup: string) => string }): unknown;
}

/** Registers the default policy, which the browser applies wherever a string is assigned as markup. */
export function installTrustedTypes(target: Window & { trustedTypes?: PolicyFactory } = window): void {
  target.trustedTypes?.createPolicy('default', { createHTML: sanitizeMarkup });
}
