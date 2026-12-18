// A small display allowlist; the sandbox and CSP provide independent isolation.
const tags = new Set('p br div span b strong i em u s blockquote pre code h1 h2 h3 h4 h5 h6 ul ol li table tbody thead tfoot tr td th hr a img'.split(' '));
const discard = new Set('script style link meta base iframe object embed form input button textarea select svg math video audio source'.split(' '));
const styles = new Set('color background-color font-size font-weight font-style text-align text-decoration border border-collapse padding margin width max-width height vertical-align white-space'.split(' '));
const maxInlineImages = 10;

function webUrl(source) {
  if (!/^https?:\/\//i.test(source)) return null;
  try {
    const url = new URL(source);
    if (!url.username && !url.password) return url;
  } catch { /* Invalid URLs stay inert. */ }
  return null;
}

function attachmentPrefixes(r2Domain, apiBase) {
  const prefixes = ['/attachments/', '/api/oss/attachments/'];
  if (location.protocol === 'https:' || location.protocol === 'http:') {
    prefixes.push(...prefixes.map(path => location.origin + path));
  }
  const domain = r2Domain && !/^https?:\/\//i.test(r2Domain) ? 'https://' + r2Domain : r2Domain;
  const storage = webUrl(domain);
  if (storage) prefixes.push(storage.href.replace(/\/+$/, '') + '/attachments/');
  if (apiBase) {
    const api = apiBase.replace(/\/+$/, '') + '/oss/attachments/';
    prefixes.push(api);
    if (api.startsWith('/')) prefixes.push(location.origin + api);
  }
  return prefixes;
}

// null denotes a non-attachment. Invalid private references never become remote images.
function inlineKey(source, prefixes) {
  let path = source.replace(/^\{\{domain\}\}\/?/, '');
  if (path.startsWith('attachments/')) path = '/' + path;
  const prefix = prefixes.find(value => path.startsWith(value));
  if (!prefix) return null;
  try {
    const name = decodeURIComponent(path.slice(prefix.length).split(/[?#]/, 1)[0]);
    return name ? 'attachments/' + name : '';
  } catch {
    return '';
  }
}

export function prepareMailHtml(html, { r2Domain = '', apiBase = '' } = {}) {
  const parsed = document.createElement('template');
  parsed.innerHTML = html || ''; // Template content is inert, including image loads.
  // Keep the cleaned elements in the template's inert document too. A detached
  // image created on the active document would start fetching on src assignment.
  const doc = parsed.content.ownerDocument;
  const prefixes = attachmentPrefixes(r2Domain, apiBase);
  const inline = new Map();
  const remote = new Map();
  let inlineCount = 0;

  function clean(node) {
    if (node.nodeType === 3) return doc.createTextNode(node.textContent);
    if (node.nodeType !== 1 || discard.has(node.localName)) return doc.createTextNode('');
    const result = doc.createElement(tags.has(node.localName) ? node.localName : 'span');
    for (const rule of (node.getAttribute('style') || '').split(';')) {
      const split = rule.indexOf(':');
      const key = rule.slice(0, split).trim().toLowerCase();
      const value = rule.slice(split + 1).trim();
      if (split > 0 && styles.has(key) && /^[#a-zA-Z0-9\s.,%()-]+$/.test(value) && !/url|expression|var\s*\(/i.test(value)) result.style.setProperty(key, value);
    }
    if (node.localName === 'img') {
      const source = (node.getAttribute('src') || '').trim();
      const url = webUrl(source);
      const key = inlineKey(url?.href || source, prefixes);
      if (key && ++inlineCount <= maxInlineImages) {
        if (!inline.has(key)) inline.set(key, inline.size);
        result.dataset.inline = inline.get(key);
      } else if (key === null && url?.protocol === 'https:') {
        remote.set(result, url.href);
      }
      result.setAttribute('alt', node.getAttribute('alt') || 'Image');
      result.style.maxWidth = '100%';
    }
    if (node.localName === 'a') {
      const url = webUrl((node.getAttribute('href') || '').trim());
      if (url) {
        result.setAttribute('href', url.href); result.setAttribute('rel', 'noopener noreferrer');
      }
    }
    for (const child of node.childNodes) result.appendChild(clean(child));
    return result;
  }
  const output = doc.createElement('div');
  for (const child of parsed.content.childNodes) output.appendChild(clean(child));
  return {
    inlineKeys: [...inline.keys()],
    inlineLimitReached: inlineCount > maxInlineImages,
    hasRemoteImages: remote.size > 0,
    render(remoteImages) {
      for (const [image, url] of remote) {
        if (remoteImages) image.setAttribute('src', url);
        else image.removeAttribute('src');
      }
      return output.innerHTML;
    },
  };
}

export function safeMailHtml(html, { remoteImages = false } = {}) {
  return prepareMailHtml(html).render(remoteImages);
}

export function mailDocument(html, remoteImages = false) {
  const mail = typeof html === 'string' ? prepareMailHtml(html) : html;
  const allowRemote = remoteImages && mail.hasRemoteImages;
  const policy = `default-src 'none'; script-src 'none'; style-src 'unsafe-inline'; img-src blob:${allowRemote ? ' https:' : ''}; frame-src 'none'; connect-src 'none'; form-action 'none'; base-uri 'none'`;
  return `<!doctype html><html><head><meta http-equiv="Content-Security-Policy" content="${policy}"><meta name="referrer" content="no-referrer"><style>body{margin:0;padding:4px;font:14px/1.6 system-ui;color:#18202b;background:#fff;overflow-wrap:anywhere}img{max-width:100%;height:auto}table{max-width:100%}pre{white-space:pre-wrap}a{color:#2463b3}blockquote{border-left:2px solid #ccd5df;padding-left:12px;margin-left:0}</style></head><body>${mail.render(allowRemote)}</body></html>`;
}

export function escapeMailText(text) {
  const node = document.createElement('span'); node.textContent = text || ''; return node.innerHTML;
}
