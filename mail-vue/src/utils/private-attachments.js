const maxAttachmentBytes = 25 * 1024 * 1024;

// Credentials go only to the configured API, never to a URL from a message.
// byteLimit may be a function of the bytes received so far, letting shared
// transfers lower or raise their cap while streaming.
export async function privateAttachmentBlob(key, signal, byteLimit = maxAttachmentBytes) {
  const name = typeof key === 'string' && key.startsWith('attachments/') ? key.slice(12) : '';
  if (!name || /[\/\\\u0000-\u001f\u007f]/.test(name) || name === '.' || name === '..') {
    throw new Error('Invalid attachment key');
  }
  const tooLarge = (limit = maxAttachmentBytes) => new RangeError(limit === maxAttachmentBytes ? 'Attachment exceeds 25 MiB' : 'Inline image limit exceeded');
  const checkSize = received => {
    const limit = Math.min(typeof byteLimit === 'function' ? byteLimit(received) : byteLimit, maxAttachmentBytes);
    if (!Number.isSafeInteger(limit) || limit <= 0 || received > limit) throw tooLarge(limit);
  };
  checkSize(0);

  signal?.throwIfAborted();
  const api = (import.meta.env.VITE_BASE_URL || '/api').replace(/\/$/, '');
  const response = await fetch(api + '/oss/attachments/' + encodeURIComponent(name), {
    headers: { Authorization: localStorage.getItem('token') || '' },
    cache: 'no-store',
    redirect: 'error',
    referrerPolicy: 'no-referrer',
    signal,
  });
  const type = response.headers.get('content-type') || 'application/octet-stream';
  // The legacy Worker may return a JSON error envelope with HTTP 200.
  try {
    if (response.status === 413) throw tooLarge();
    checkSize(Number(response.headers.get('content-length')) || 0);
  } catch (error) {
    await response.body?.cancel();
    throw error;
  }
  if (!response.ok || !response.body || /^text\/html\b/i.test(type)) {
    await response.body?.cancel();
    throw new Error('Attachment unavailable');
  }

  const legacyError = /^application\/json\b/i.test(type);
  const reader = response.body.getReader();
  const cancel = () => reader.cancel().catch(() => {});
  signal?.addEventListener('abort', cancel, { once: true });
  const parts = [];
  let size = 0;
  try {
    while (true) {
      signal?.throwIfAborted();
      const { done, value } = await reader.read();
      if (done) break;
      size += value.byteLength;
      checkSize(size);
      if (legacyError && size > 4096) throw new Error('Attachment unavailable');
      parts.push(value);
    }
    signal?.throwIfAborted();
    const blob = new Blob(parts, { type });
    if (legacyError) {
      const error = await new Response(blob).json().catch(() => null);
      if (error?.code === 413) throw tooLarge();
      throw new Error('Attachment unavailable');
    }
    return blob;
  } catch (error) {
    await cancel();
    throw error;
  } finally {
    signal?.removeEventListener('abort', cancel);
    reader.releaseLock();
  }
}

export function safeFilename(name) {
  const filename = (name || 'attachment').replace(/[\\/\u0000-\u001f\u007f]/g, '_').slice(0, 180);
  return filename === '.' || filename === '..' ? 'attachment' : filename;
}
