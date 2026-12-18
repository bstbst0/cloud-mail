import { after, before, test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import vue from '@vitejs/plugin-vue';
import { build } from 'vite';

const { chromium } = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const site = 'https://mail.example';
const image = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64');
const photo = { attId: 1, key: 'attachments/image.png', filename: 'Image.png', size: image.length, mimeType: 'image/png' };
const note = { attId: 2, key: 'attachments/note.txt', filename: 'Note.txt', size: 4, mimeType: 'text/plain' };
const assets = new Map();
let browser;

before(async () => {
  // Compile the actual Vue views in memory, independent of any local .env or release build.
  const { output } = await build({
    configFile: false,
    envFile: false,
    publicDir: false,
    logLevel: 'error',
    plugins: [vue()],
    resolve: { alias: { '@': fileURLToPath(new URL('../src', import.meta.url)) } },
    define: { 'import.meta.env.VITE_BASE_URL': JSON.stringify('/api') },
    build: {
      target: 'es2022', write: false, cssCodeSplit: false, minify: false,
      rollupOptions: {
        input: fileURLToPath(new URL('reader-fixture.js', import.meta.url)),
        output: { entryFileNames: 'fixture.js' },
      },
    },
  });
  for (const file of output) {
    if (file.type === 'chunk') assets.set('/' + file.fileName, { body: file.code, contentType: 'text/javascript' });
    if (file.fileName.endsWith('.css')) assets.set('/style.css', { body: file.source, contentType: 'text/css' });
  }
  browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_PATH || '/usr/bin/chromium',
    headless: true,
    args: ['--no-sandbox', '--disable-background-networking'],
  });
});
after(async () => { await browser?.close(); });

async function fixture(t, path = '/message') {
  const page = await browser.newPage({ serviceWorkers: 'block' });
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  t.after(async () => {
    await page.close();
    assert.deepEqual(errors, []);
  });
  page.setDefaultTimeout(7000);
  // No browser request can reach a network service. Tests add narrower routes for fixture data.
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    if (url.origin !== site) {
      errors.push('Unexpected external request to ' + url.origin);
      return route.abort();
    }
    if (url.pathname === path) {
      return route.fulfill({
        contentType: 'text/html',
        body: '<!doctype html><link rel="stylesheet" href="/style.css"><div id="main-content" tabindex="-1" style="height: 100%"><div id="app"></div></div><script type="module" src="/fixture.js"></script>',
      });
    }
    const asset = assets.get(url.pathname);
    return asset ? route.fulfill(asset) : route.abort();
  });
  await page.goto(site + path);
  await page.locator('#app[data-v-app]').waitFor();
  return page;
}

async function read(page, data) {
  await page.evaluate(data => window.readMessage(data), data);
}

const button = (page, name) => page.getByRole('button', { name, exact: true });
const consent = page => page.getByRole('button', { name: /Load remote images/ });
const frame = page => page.frameLocator('iframe.content-html');

test('login and registration provide keyboard domain selection and usable labels on short screens', async t => {
  const page = await fixture(t, '/login');
  await page.setViewportSize({ width: 360, height: 500 });
  await page.emulateMedia({ reducedMotion: 'reduce' });
  assert.equal(await page.locator('.cloud').first().evaluate(el => getComputedStyle(el).animationName), 'none');
  const email = page.getByLabel('Email', { exact: true }).filter({ visible: true });
  await email.focus();
  await page.keyboard.press('Tab');
  const domain = page.getByRole('combobox', { name: 'Domain' });
  assert.equal(await domain.evaluate(el => document.activeElement === el), true);
  await page.keyboard.press('ArrowDown');
  assert.equal(await domain.inputValue(), '@mail.example');
  await page.keyboard.press('Tab');
  assert.equal(await page.evaluate(() => document.activeElement.autocomplete), 'current-password');
  await page.locator('button.switch').click();
  assert.equal(await domain.inputValue(), '@mail.example');
  assert.equal(await page.getByLabel('Confirm password', { exact: true }).getAttribute('autocomplete'), 'new-password');
  await page.getByLabel('Invite Code', { exact: true }).focus();
  const switchForm = page.locator('button.switch');
  await switchForm.scrollIntoViewIfNeeded();
  const box = await switchForm.boundingBox();
  assert.ok(box.y >= 0 && box.y + box.height <= 501);
  assert.ok(await page.locator('.form-wrapper').evaluate(el => el.scrollWidth <= el.clientWidth));
});

test('login submits once on Enter and recovers from network changes and rejection', async t => {
  const page = await fixture(t, '/login');
  const context = page.context();
  const signIn = button(page, 'Sign in');
  await context.setOffline(true);
  await page.locator('.offline-alert').waitFor();
  assert.ok(await signIn.isDisabled());
  await context.setOffline(false);
  await page.locator('.offline-alert').waitFor({ state: 'hidden' });
  const requests = [];
  let release;
  const held = new Promise(resolve => { release = resolve; });
  await page.route('**/api/login', async route => {
    requests.push(route.request().postDataJSON().email);
    await held;
    await route.fulfill({ json: { code: 400, message: 'Fixture declined' } });
  });
  await page.locator('#login-email').fill('reader');
  await page.getByRole('combobox', { name: 'Domain' }).selectOption('@mail.example');
  await page.locator('#login-password').fill('fixture');
  const started = page.waitForRequest('**/api/login');
  await page.keyboard.press('Enter');
  await started;
  await page.keyboard.press('Enter');
  await page.locator('#login-password').evaluate(el => el.form.requestSubmit());
  assert.ok(await signIn.isDisabled());
  release();
  await page.getByText('Fixture declined').waitFor();
  assert.deepEqual(requests, ['reader@mail.example']);
  assert.ok(await signIn.isEnabled());
});

test('only renderable HTTPS images offer consent, separately for each message', async t => {
  const page = await fixture(t);
  const requests = [];
  await page.route('**://media.example/**', route => {
    requests.push(route.request());
    return route.fulfill({ contentType: 'image/png', body: image });
  });
  await read(page, { content: '<p>Agenda</p><a href="https://media.example/guide">Guide</a><img src="http://media.example/map.png"><img src="cid:photo">' });
  await frame(page).getByText('Agenda').waitFor();
  assert.equal(await consent(page).count(), 0);
  assert.equal(await frame(page).locator('img[src]').count(), 0);

  const content = '<p>Map</p><img src="https://media.example/map.png">';
  await read(page, { content });
  await frame(page).getByText('Map').waitFor();
  assert.equal(await page.locator('iframe').getAttribute('sandbox'), 'allow-same-origin');
  assert.equal(await page.locator('iframe').getAttribute('referrerpolicy'), 'no-referrer');
  assert.match(await page.locator('iframe').getAttribute('srcdoc'), /img-src blob:;/);
  assert.equal(await frame(page).locator('img[src]').count(), 0);
  assert.equal(requests.length, 0);

  await consent(page).press('Enter');
  await frame(page).locator('img[src^="https:"]').waitFor();
  assert.equal(requests.length, 1);
  assert.equal(requests[0].headers().authorization, undefined);
  assert.equal(requests[0].headers().referer, undefined);
  assert.equal(await consent(page).count(), 0);

  await page.evaluate(html => window.replaceBody(html), content.replace('Map', 'Revised map'));
  await frame(page).getByText('Revised map').waitFor();
  assert.equal(await consent(page).count(), 1);
  assert.equal(requests.length, 1);
  await consent(page).press('Enter');
  await frame(page).locator('img[src^="https:"]').waitFor();
  assert.equal(requests.length, 2);

  await read(page, { content: content.replace('Map', 'Next map') });
  await frame(page).getByText('Next map').waitFor();
  assert.equal(await consent(page).count(), 1);
  assert.equal(await frame(page).locator('img[src]').count(), 0);
  assert.equal(requests.length, 2);
  await read(page, { text: 'Plain message' });
  await page.getByText('Plain message').waitFor();
  assert.equal(await consent(page).count(), 0);
  assert.equal(await page.locator('iframe').count(), 0);
});

test('local inline formats share one authorized blob and never offer remote loading', async t => {
  const page = await fixture(t);
  const requests = [];
  await page.route('**/attachments/**', route => {
    requests.push(route.request());
    return route.fulfill({ contentType: 'application/octet-stream', body: image });
  });
  const sources = [
    '{{domain}}attachments/chart.郵件', '/attachments/chart.郵件', 'attachments/chart.郵件',
    'https://storage.example/attachments/chart.%E9%83%B5%E4%BB%B6',
    '/api/oss/attachments/chart.郵件', site + '/api/oss/attachments/chart.郵件',
  ];
  await read(page, { content: sources.map(src => '<img src="' + src + '">').join('') });
  await frame(page).locator('img[src^="blob:"]').nth(sources.length - 1).waitFor();
  const urls = await frame(page).locator('img').evaluateAll(images => images.map(img => img.src));
  assert.equal(new Set(urls).size, 1);
  assert.equal(await consent(page).count(), 0);
  assert.equal(requests.length, 1);
  assert.equal(requests[0].url(), site + '/api/oss/attachments/chart.%E9%83%B5%E4%BB%B6');
  assert.equal(requests[0].headers().authorization, 'fixture-jwt');
});

test('consenting during private image loading never bypasses the API or reloads the remote image', async t => {
  const page = await fixture(t);
  const urls = [];
  let finish;
  const ready = new Promise(resolve => { finish = resolve; });
  await page.route('**/attachments/**', async route => {
    urls.push(route.request().url());
    await ready;
    return route.fulfill({ contentType: 'application/octet-stream', body: image });
  });
  await page.route('https://media.example/**', route => {
    urls.push(route.request().url());
    return route.fulfill({ contentType: 'image/png', body: image });
  });
  await read(page, {
    content: '<img src="https://storage.example/attachments/image.png"><img src="https://media.example/map.png">',
    attList: [photo],
  });
  await page.getByText('Loading embedded images…').waitFor();
  // Inline loading is not a manual attachment action.
  assert.ok(await button(page, 'Preview: Image.png').isEnabled());
  assert.equal(await page.getByText('Loading attachment…').count(), 0);
  await consent(page).press('Space');
  await frame(page).locator('img[src^="https:"]').waitFor();
  finish();
  await frame(page).locator('img[src^="blob:"]').waitFor();
  assert.deepEqual(urls, [site + '/api/oss/attachments/image.png', 'https://media.example/map.png']);
  assert.ok(await button(page, 'Download: Image.png').isEnabled());
});

test('automatic rendering stops at the byte budget even for unadvertised streams', async t => {
  const page = await fixture(t);
  await page.evaluate(png => {
    let requests = 0;
    window.transfers = { cancelled: false, urls: [] };
    window.fetch = async url => {
      window.transfers.urls.push(url);
      const chunk = new Uint8Array(2 * 1024 * 1024);
      chunk.set(png);
      if (++requests <= 2) return new Response(chunk);
      return new Response(new ReadableStream({
        pull(controller) { controller.enqueue(chunk); },
        cancel() { window.transfers.cancelled = true; },
      }));
    };
  }, [...image]);
  await read(page, { content: [1, 2, 3, 4].map(id => '<img src="attachments/' + id + '.png">').join('') });
  await page.getByText(/5 MiB/).waitFor();
  await frame(page).locator('img[src^="blob:"]').nth(1).waitFor();
  assert.equal(await frame(page).locator('img[src]').count(), 2);
  assert.deepEqual(await page.evaluate(() => window.transfers), {
    cancelled: true,
    urls: ['/api/oss/attachments/1.png', '/api/oss/attachments/2.png', '/api/oss/attachments/3.png'],
  });
});

test('the private image count is bounded and changing account releases all object URLs', async t => {
  const page = await fixture(t);
  const urls = [];
  await page.route('**/api/oss/**', route => {
    urls.push(route.request().url());
    return route.fulfill({ contentType: 'application/octet-stream', body: image });
  });
  await page.evaluate(() => {
    const revoke = URL.revokeObjectURL;
    window.revoked = [];
    URL.revokeObjectURL = url => { window.revoked.push(url); revoke(url); };
  });
  await read(page, { content: Array.from({ length: 12 }, (_, i) => '<img src="attachments/chart' + i + '.png">').join('') });
  await page.getByText(/10 embedded images/).waitFor();
  await frame(page).locator('img[src^="blob:"]').nth(9).waitFor();
  assert.equal(urls.length, 10);
  const sources = await frame(page).locator('img[src]').evaluateAll(images => images.map(img => img.src));
  assert.equal(sources.length, 10);
  await page.evaluate(() => window.changeAccount());
  await page.getByText('No messages found').waitFor();
  assert.deepEqual(await page.evaluate(() => window.revoked), sources);
});

test('retry accounts for already displayed images and leaves the body readable', async t => {
  const page = await fixture(t);
  let attempts = 0;
  const urls = [];
  const threeMiB = Buffer.alloc(3 * 1024 * 1024);
  image.copy(threeMiB);
  await page.route('**/api/oss/**', route => {
    const url = route.request().url();
    urls.push(url);
    if (url.endsWith('/first.png') && ++attempts === 1) return route.fulfill({ status: 404 });
    return route.fulfill({ contentType: 'application/octet-stream', body: threeMiB });
  });
  await read(page, { content: '<p>Schedule</p><img src="attachments/first.png"><img src="attachments/second.png">' });
  await page.getByText('Some embedded images could not be loaded.').waitFor();
  const second = frame(page).locator('img').nth(1);
  const original = await second.getAttribute('src');
  assert.match(original, /^blob:/);
  await button(page, 'Retry').press('Enter');
  await page.getByText(/5 MiB/).waitFor();
  assert.equal(await frame(page).locator('img[src]').count(), 1);
  assert.equal(await second.getAttribute('src'), original);
  assert.ok(await frame(page).getByText('Schedule').isVisible());
  assert.deepEqual(urls, ['first.png', 'second.png', 'first.png'].map(name => site + '/api/oss/attachments/' + name));
});

test('cancel stops the inline queue, retry works, and a message switch aborts the old transfer', async t => {
  const page = await fixture(t);
  await page.evaluate(png => {
    window.calls = [];
    window.aborted = [];
    window.fetch = async (url, { signal }) => {
      window.calls.push(url);
      if (window.calls.length === 2) return new Response(new Uint8Array(png));
      return new Promise((resolve, reject) => {
        signal.addEventListener('abort', () => {
          window.aborted.push(url);
          reject(signal.reason);
        });
      });
    };
  }, [...image]);
  await read(page, { content: '<p>Album</p><img src="attachments/a.png"><img src="attachments/b.png">' });
  await frame(page).getByText('Album').waitFor();
  await button(page, 'Cancel').press('Enter');
  await page.getByText('Stopped loading embedded images.').waitFor();
  assert.equal(await page.evaluate(() => window.calls.length), 1);
  await button(page, 'Retry').press('Enter');
  await frame(page).locator('img[src^="blob:"]').waitFor();
  await read(page, { text: 'Next message' });
  await page.getByText('Next message').waitFor();
  assert.deepEqual(await page.evaluate(() => window.aborted), ['/api/oss/attachments/a.png', '/api/oss/attachments/b.png']);
  assert.equal(await page.getByRole('alert').count(), 0);
});

test('keyboard preview, download and supported file sharing reuse one private transfer', async t => {
  const page = await fixture(t);
  await page.setViewportSize({ width: 340, height: 640 });
  const urls = [];
  await page.route('**/api/oss/**', route => {
    urls.push(route.request().url());
    return route.fulfill({ contentType: 'application/octet-stream', body: image });
  });
  await page.evaluate(() => {
    navigator.canShare = ({ files }) => files.length === 1;
    navigator.share = async data => {
      const [file] = data.files;
      window.shared = { fields: Object.keys(data), name: file.name, type: file.type, size: file.size };
    };
  });
  await read(page, { text: 'Album', attList: [photo, note] });
  assert.equal(await button(page, 'Preview: Note.txt').count(), 0);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  const preview = button(page, 'Preview: Image.png');
  await preview.press('Enter');
  const displayed = page.locator('.el-image-viewer__img[src^="blob:"]');
  await displayed.waitFor();
  await displayed.evaluate(img => img.decode());
  await button(page, 'Rotate right').press('Enter');
  assert.match(await displayed.getAttribute('style'), /rotate\(90deg\)/);
  await page.keyboard.press('Escape');
  await page.locator('.el-image-viewer__img').waitFor({ state: 'detached' });
  assert.ok(await preview.evaluate(element => element === document.activeElement));
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    button(page, 'Download: Image.png').press('Space'),
  ]);
  assert.equal(download.suggestedFilename(), photo.filename);
  assert.deepEqual(await readFile(await download.path()), image);
  await button(page, 'Share: Image.png').press('Enter');
  assert.deepEqual(await page.evaluate(() => window.shared), {
    fields: ['files'], name: photo.filename, type: photo.mimeType, size: image.length,
  });
  assert.deepEqual(urls, [site + '/api/oss/attachments/image.png']);
});

test('preview and inline decode errors keep legacy files downloadable by keyboard', async t => {
  const page = await fixture(t);
  let transfers = 0;
  await page.route('**/api/oss/**', route => {
    transfers++;
    return route.fulfill({ contentType: 'application/octet-stream', body: 'incomplete image' });
  });
  await read(page, {
    content: '<p>Agenda</p><img src="attachments/image.png">',
    attList: [{ ...photo, filename: null, size: null }],
  });
  await page.getByText('Some embedded images could not be loaded.').waitFor();
  assert.ok(await frame(page).getByText('Agenda').isVisible());
  const preview = button(page, 'Preview: Unnamed attachment');
  await preview.press('Space');
  await page.getByText('Could not preview this image. You can still download it.').waitFor();
  await button(page, 'Close preview').press('Enter');
  assert.ok(await preview.evaluate(element => element === document.activeElement));
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    button(page, 'Download: Unnamed attachment').press('Enter'),
  ]);
  assert.equal(download.suggestedFilename(), 'Unnamed attachment');
  assert.equal(await readFile(await download.path(), 'utf8'), 'incomplete image');
  assert.equal(transfers, 1);
});

test('a delayed share waits for a fresh gesture and dismissed shares keep the cached file', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    window.transfers = 0;
    window.fetch = async () => { window.transfers++; return new Response('note'); };
    window.activation = { isActive: false };
    Object.defineProperty(navigator, 'userActivation', { configurable: true, get: () => window.activation });
    navigator.canShare = ({ files }) => files[0].type === 'text/plain';
    window.shareCalls = 0;
    navigator.share = async () => {
      window.shareCalls++;
      throw new DOMException('Dismissed', 'AbortError');
    };
  });
  await read(page, { text: 'Notes', attList: [photo, note] });
  assert.equal(await button(page, 'Share: Image.png').count(), 0);
  const share = button(page, 'Share: Note.txt');
  await share.press('Enter');
  await page.getByText('File ready. Select Share again to choose an app.').waitFor();
  assert.equal(await page.evaluate(() => window.shareCalls), 0);
  await page.evaluate(() => { window.activation.isActive = true; });
  await share.press('Enter');
  await page.waitForFunction(() => window.shareCalls === 1);
  assert.equal(await page.evaluate(() => window.transfers), 1);
  assert.equal(await page.getByRole('alert').count(), 0);
  assert.ok(await share.isEnabled());
});

test('cancel interrupts an active stream and an oversized response never starts a download', async t => {
  const page = await fixture(t);
  const downloads = [];
  page.on('download', download => downloads.push(download.suggestedFilename()));
  await page.evaluate(() => {
    window.fetch = async url => {
      if (url.endsWith('.txt')) return Response.json({ code: 413, message: 'Attachment exceeds download limit' });
      return new Response(new ReadableStream({
        start(controller) { controller.enqueue(new Uint8Array(100)); },
        cancel() { window.cancelled = true; },
      }));
    };
  });
  await read(page, { text: 'Files', attList: [photo, note] });
  await button(page, 'Download: Image.png').press('Enter');
  await button(page, 'Cancel: Image.png').press('Enter');
  await page.getByText('Loading attachment…').waitFor({ state: 'detached' });
  assert.ok(await page.evaluate(() => window.cancelled));
  await button(page, 'Download: Note.txt').press('Enter');
  await page.getByText('This attachment exceeds the 25 MiB download limit.').waitFor();
  assert.deepEqual(downloads, []);
});

test('per-file loading, cancellation and a retryable legacy API error remain independent', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    window.calls = [];
    window.fetch = async (url, { signal }) => {
      window.calls.push(url);
      if (url.endsWith('.png')) {
        return new Promise((resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason)));
      }
      if (window.calls.length === 2) return Response.json({ code: 404, message: 'Missing' });
      return new Response('note', { headers: { 'Content-Type': 'application/octet-stream' } });
    };
  });
  await read(page, { text: 'Files', attList: [photo, note] });
  const loadPhoto = button(page, 'Download: Image.png');
  await loadPhoto.press('Enter');
  await page.getByText('Loading attachment…').waitFor();
  assert.ok(await loadPhoto.isDisabled());
  assert.ok(await button(page, 'Preview: Image.png').isDisabled());
  await button(page, 'Download: Note.txt').press('Enter');
  await page.getByText('Could not load this attachment. Try again.').waitFor();
  assert.ok(await loadPhoto.isDisabled());
  await button(page, 'Cancel: Image.png').press('Enter');
  await page.getByText('Loading attachment…').waitFor({ state: 'detached' });
  assert.ok(await loadPhoto.isEnabled());
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    button(page, 'Download: Note.txt').press('Enter'),
  ]);
  assert.equal(await readFile(await download.path(), 'utf8'), 'note');
  assert.equal(await page.getByRole('alert').count(), 0);
  assert.deepEqual(await page.evaluate(() => window.calls), [
    '/api/oss/attachments/image.png', '/api/oss/attachments/note.txt', '/api/oss/attachments/note.txt',
  ]);
});

test('inline images and attachment actions for the same file keep separate cancel scopes', async t => {
  const page = await fixture(t);
  await page.evaluate(png => {
    window.calls = [];
    window.aborted = 0;
    window.fetch = async (url, { signal }) => {
      window.calls.push(url);
      return new Promise((resolve, reject) => {
        window.release = () => resolve(new Response(new Uint8Array(png)));
        signal.addEventListener('abort', () => { window.aborted++; reject(signal.reason); });
      });
    };
  }, [...image]);
  await read(page, { content: '<p>Chart</p><img src="attachments/image.png">', attList: [photo] });
  await page.getByText('Loading embedded images…').waitFor();
  const previewButton = button(page, 'Preview: Image.png');
  const downloadButton = button(page, 'Download: Image.png');
  assert.equal(await page.getByText('Loading attachment…').count(), 0);
  assert.ok(await previewButton.isEnabled());
  assert.ok(await downloadButton.isEnabled());

  await downloadButton.press('Enter');
  await page.getByText('Loading attachment…').waitFor();
  assert.ok(await downloadButton.isDisabled());
  await button(page, 'Cancel: Image.png').press('Enter');
  await page.getByText('Loading attachment…').waitFor({ state: 'detached' });
  assert.ok(await page.getByText('Loading embedded images…').isVisible());
  assert.ok(await downloadButton.isEnabled());
  assert.equal(await page.evaluate(() => window.aborted), 0);

  await previewButton.press('Enter');
  await page.getByText('Loading attachment…').waitFor();
  await page.locator('.inline-status').getByRole('button', { name: 'Cancel', exact: true }).press('Enter');
  await page.getByText('Stopped loading embedded images.').waitFor();
  assert.ok(await page.getByText('Loading attachment…').isVisible());
  assert.equal(await page.evaluate(() => window.aborted), 0);
  await page.evaluate(() => window.release());
  await page.locator('.el-image-viewer__img[src^="blob:"]').waitFor();
  assert.equal(await frame(page).locator('img[src]').count(), 0);
  await page.keyboard.press('Escape');
  await page.locator('.el-image-viewer__img').waitFor({ state: 'detached' });
  await button(page, 'Retry').press('Enter');
  await frame(page).locator('img[src^="blob:"]').waitFor();
  assert.deepEqual(await page.evaluate(() => window.calls), ['/api/oss/attachments/image.png']);
  assert.equal(await page.getByRole('alert').count(), 0);
});

test('a shared transfer stops only the inline scope at its byte budget', async t => {
  const page = await fixture(t);
  const downloaded = page.waitForEvent('download');
  await page.evaluate(() => {
    window.calls = 0;
    window.fetch = async () => {
      window.calls++;
      await new Promise(resolve => { window.release = resolve; });
      let sent = 0;
      return new Response(new ReadableStream({
        pull(controller) {
          if (sent++ === 6) return controller.close();
          controller.enqueue(new Uint8Array(1024 * 1024));
        },
      }));
    };
  });
  await read(page, { content: '<p>Scan</p><img src="attachments/image.png">', attList: [{ ...photo, size: null }] });
  await page.getByText('Loading embedded images…').waitFor();
  await button(page, 'Download: Image.png').press('Enter');
  await page.evaluate(() => window.release());
  await page.getByText(/5 MiB/).waitFor();
  const download = await downloaded;
  assert.equal((await readFile(await download.path())).length, 6 * 1024 * 1024);
  assert.equal(await page.evaluate(() => window.calls), 1);
  assert.equal(await frame(page).locator('img[src]').count(), 0);
  assert.equal(await page.getByRole('alert').count(), 0);
});

test('the preview is a labelled modal dialog and an account change moves focus to a safe target', async t => {
  const page = await fixture(t);
  await page.route('**/api/oss/**', route => route.fulfill({ contentType: 'application/octet-stream', body: image }));
  await read(page, { text: 'Album', attList: [photo] });
  const preview = button(page, 'Preview: Image.png');
  await preview.press('Enter');
  const dialog = page.getByRole('dialog', { name: 'Preview: Image.png' });
  await dialog.waitFor();
  assert.equal(await dialog.getAttribute('aria-modal'), 'true');
  assert.ok(await dialog.evaluate(element => element.contains(document.activeElement)));
  for (let i = 0; i < 8; i++) {
    await page.keyboard.press(i % 2 ? 'Shift+Tab' : 'Tab');
    await page.keyboard.press('Tab');
    assert.ok(await dialog.evaluate(element => element.contains(document.activeElement)));
  }
  await page.keyboard.press('Escape');
  await dialog.waitFor({ state: 'detached' });
  assert.ok(await preview.evaluate(element => element === document.activeElement));

  await preview.press('Enter');
  await dialog.waitFor();
  await page.evaluate(() => window.changeAccount());
  await page.getByText('No messages found').waitFor();
  assert.equal(await page.locator('.el-image-viewer__wrapper').count(), 0);
  await page.waitForFunction(() => document.activeElement.id === 'main-content');
  await page.waitForTimeout(100);
  assert.equal(await page.evaluate(() => document.activeElement.id), 'main-content');
});

test('composer keyboard picker, removal, count limit and cancellation keep file selection atomic', async t => {
  const page = await fixture(t, '/compose');
  const pick = async files => {
    const [chooser] = await Promise.all([page.waitForEvent('filechooser'), button(page, 'Add attachments').press('Enter')]);
    await chooser.setFiles(files);
  };
  const file = { name: 'Notes.txt', mimeType: 'text/plain', buffer: Buffer.from('fixture') };
  await pick([file]);
  await button(page, 'Remove Notes.txt').waitFor();
  await pick(Array.from({ length: 10 }, (_, i) => ({ ...file, name: i + '.txt' })));
  await page.getByText(/10 attachments/).waitFor();
  assert.equal(await page.locator('.att-item').count(), 1);
  await button(page, 'Remove Notes.txt').press('Space');
  assert.equal(await page.locator('.att-item').count(), 0);
  await page.evaluate(() => {
    window.FileReader = class {
      readAsDataURL() {}
      abort() { window.readCancelled = true; this.onabort(); this.onloadend(); }
    };
  });
  await pick([file]);
  await page.getByText('Reading attachments…').waitFor();
  assert.ok(await button(page, 'Send').isDisabled());
  await button(page, 'Cancel').press('Space');
  assert.ok(await page.evaluate(() => window.readCancelled));
  assert.ok(await button(page, 'Send').isEnabled());
  assert.equal(await page.locator('.att-item').count(), 0);
});
