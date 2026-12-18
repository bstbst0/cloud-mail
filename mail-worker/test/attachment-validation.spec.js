import { fetchMock } from 'cloudflare:test';
import { beforeEach, afterEach, describe, expect, it } from 'vitest';
import { setup, request, legacyToken } from './fixtures';
import base64Utils from '../src/utils/base64-utils';

let tokens;
beforeEach(async () => { tokens = await setup(); fetchMock.activate(); fetchMock.disableNetConnect(); });
afterEach(() => { fetchMock.assertNoPendingInterceptors(); fetchMock.deactivate(); });

const nativeSend = (operationId, attachments) => ({ operationId, accountId: 1, to: ['user2@example.com'], cc: [], bcc: [], subject: 'Synthetic attachment validation', text: 'hello', html: '<p>hello</p>', attachments });
const legacySend = attachments => ({ accountId: 1, sendType: 'send', receiveEmail: ['user2@example.com'], subject: 'fixture', text: 'hello', content: '<p>hello</p>', attachments });
// Six MiB of binary data encoded as eight million base64 characters, well below the 20 MiB budget.
const bigBase64 = 'QUJD'.repeat(2 * 1024 * 1024);
const bigNative = { name: 'large.pdf', mimeType: 'application/pdf', contentBase64: bigBase64 };
const bigLegacy = { filename: 'large.pdf', type: 'application/pdf', content: bigBase64 };

describe('Bounded linear base64 attachment validation', () => {
 it('matches the previous regex exactly across exhaustive alphabet and padding combinations', () => {
  const regex = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/;
  const chars = ['A', 'a', '0', '+', '/', '=', '!', ' ', 'é'];
  const samples = ['', 'YQ==', 'YWE=', 'YWFh', 'YQ=', 'Y===', 'YQ=a', '=YQ=', 'YQ==YQ==', 'Y!=='];
  let seed = 42;
  const rand = () => (seed = (seed * 1103515245 + 12345) % 2147483648) / 2147483648;
  for (let i = 0; i < 20000; i++) {
   const len = Math.floor(rand() * 13);
   samples.push(Array.from({ length: len }, () => chars[Math.floor(rand() * chars.length)]).join(''));
  }
  for (const s of samples) expect(base64Utils.isValidBase64(s)).toBe(regex.test(s));
 });
 it('accepts valid multi-MiB base64 content in linear time on the native send route', async () => {
  const result = await request('/app/v1/send', tokens[1], 'POST', nativeSend('fixture-big-native', [bigNative]));
  expect(result.code).toBe(200);
  expect(result.data.status).toBe('sent');
  const mail = (await request(`/app/v1/messages/${result.data.messageId}`, tokens[1])).data;
  expect(mail.attachments).toHaveLength(1);
  expect(mail.attachments[0].size).toBe(6 * 1024 * 1024);
 });
 it('accepts valid multi-MiB base64 content on the legacy web send route', async () => {
  const legacy = await legacyToken();
  const result = await request('/email/send', legacy, 'POST', legacySend([bigLegacy]));
  expect(result.code).toBe(200);
 });
 it('accepts padded multi-MiB endings on both send routes', async () => {
  for (const [padIndex, ending] of [['one', 'QU=='], ['two', 'QUJ=']]) {
   const padded = bigBase64.slice(0, -4) + ending;
   const native = await request('/app/v1/send', tokens[1], 'POST', nativeSend(`fixture-padded-${padIndex}`, [{ ...bigNative, contentBase64: padded }]));
   expect(native.code).toBe(200);
   const legacy = await legacyToken();
   const web = await request('/email/send', legacy, 'POST', legacySend([{ ...bigLegacy, content: padded }]));
   expect(web.code).toBe(200);
  }
 });
 it('rejects malformed multi-MiB base64 at every boundary on the native send route', async () => {
  const cases = [
   bigBase64.slice(0, -1), // length not a multiple of four
   '!' + bigBase64.slice(1), // invalid character at the start
   bigBase64.slice(0, 4 * 1024 * 1024) + '-' + bigBase64.slice(4 * 1024 * 1024 + 1), // invalid character in the middle
   bigBase64.slice(0, -2) + '=A', // padding at the third position without a trailing pad
   bigBase64.slice(0, -4) + '=ABC', // padding before the final two characters
   bigBase64.slice(0, -4) + 'AB=A', // padding not at the end
   bigBase64.slice(0, -4) + 'A===', // excess padding
  ];
  for (let i = 0; i < cases.length; i++) {
   const result = await request('/app/v1/send', tokens[1], 'POST', nativeSend(`fixture-bad-native-${i}`, [{ ...bigNative, contentBase64: cases[i] }]));
   expect(result.code).toBe(400);
  }
 });
 it('rejects malformed multi-MiB base64 at every boundary on the legacy web send route', async () => {
  const legacy = await legacyToken();
  const cases = [
   bigBase64.slice(0, -1),
   '!' + bigBase64.slice(1),
   bigBase64.slice(0, 4 * 1024 * 1024) + '-' + bigBase64.slice(4 * 1024 * 1024 + 1),
   bigBase64.slice(0, -2) + '=A',
   bigBase64.slice(0, -4) + '=ABC',
   bigBase64.slice(0, -4) + 'AB=A',
   bigBase64.slice(0, -4) + 'A===',
  ];
  for (const content of cases) {
   expect((await request('/email/send', legacy, 'POST', legacySend([{ ...bigLegacy, content }]))).code).toBe(400);
  }
 });
 it('keeps byte and count caps on both send routes', async () => {
  const sevenMiBChars = 'QUJD'.repeat(1.75 * 1024 * 1024); // four attachments decode past the 20 MiB budget inside the 30 MiB body limit
  const oversized = Array.from({ length: 4 }, () => ({ ...bigNative, contentBase64: sevenMiBChars }));
  expect((await request('/app/v1/send', tokens[1], 'POST', nativeSend('fixture-oversized', oversized))).code).toBe(413);
  expect((await request('/app/v1/send', tokens[1], 'POST', nativeSend('fixture-many', Array.from({ length: 11 }, () => ({ name: 'x.txt', mimeType: 'text/plain', contentBase64: 'YQ==' }))))).code).toBe(413);
  const legacy = await legacyToken();
  expect((await request('/email/send', legacy, 'POST', legacySend(oversized.map(a => ({ filename: a.name, type: a.mimeType, content: a.contentBase64 }))))).code).toBe(413);
  expect((await request('/email/send', legacy, 'POST', legacySend(Array.from({ length: 11 }, () => ({ filename: 'x.txt', type: 'text/plain', content: 'YQ==' }))))).code).toBe(413);
 });
});
