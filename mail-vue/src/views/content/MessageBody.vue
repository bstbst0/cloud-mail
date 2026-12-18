<template>
  <div class="message-body">
    <button v-if="mail.hasRemoteImages && !remoteImages" class="remote-consent" type="button"
            @click="remoteImages = true">{{ $t('loadRemoteImages') }}</button>

    <div v-if="inlineStatus" class="inline-status">
      <span role="status">{{ $t(inlineStatus) }}</span>
      <button v-if="inlineStatus === 'loadingInlineImages'" type="button" @click="cancel(inlineScope)">
        {{ $t('cancel') }}
      </button>
      <button v-else-if="inlineStatus !== 'inlineImageLimit'" type="button" @click="loadInlineImages">
        {{ $t('retry') }}
      </button>
    </div>
    <p v-if="inlineDecodeError && !inlineStatus" role="status">{{ $t('inlineImageError') }}</p>
    <ShadowHtml v-if="email.content" :html="mail" :remote-images="remoteImages" :inline-urls="inlineUrls"
                @inline-error="inlineDecodeError = true" />
    <pre v-else class="email-text">{{ email.text }}</pre>

    <section class="attachments" v-if="attachments.length" :aria-label="$t('attachments')">
      <div class="attachment-title">
        <strong>{{ $t('attachments') }}</strong>
        <span>{{ $t('attCount', { total: attachments.length }) }}</span>
      </div>
      <ul>
        <li v-for="att in attachments" :key="att.attId" class="attachment">
          <div class="attachment-info">
            <Icon v-bind="getIconByName(att.filename)" aria-hidden="true" />
            <bdi>{{ att.filename }}</bdi>
            <span v-if="Number.isSafeInteger(att.size) && att.size >= 0" class="attachment-size">{{ formatBytes(att.size) }}</span>
          </div>
          <div class="attachment-actions">
            <button v-if="isImage(att)" type="button" class="attachment-preview"
                    :aria-label="$t('preview') + ': ' + att.filename" :disabled="loading.has(fileScope(att))"
                    @click="openAttachment(att, 'preview', $event.currentTarget)">{{ $t('preview') }}</button>
            <button class="attachment-download" type="button" :aria-label="$t('download') + ': ' + att.filename"
                    :disabled="loading.has(fileScope(att))" @click="openAttachment(att, 'download')">{{ $t('download') }}</button>
            <button v-if="canShare(att)" type="button" :aria-label="$t('share') + ': ' + att.filename"
                    :disabled="loading.has(fileScope(att)) || sharing" @click="openAttachment(att, 'share')">{{ $t('share') }}</button>
          </div>
          <div v-if="loading.has(fileScope(att))" class="attachment-status">
            <span role="status">{{ $t('loadingAttachment') }}</span>
            <button type="button" :aria-label="$t('cancel') + ': ' + att.filename" @click="cancel(fileScope(att))">
              {{ $t('cancel') }}
            </button>
          </div>
          <p v-if="errors.has(att.key)" role="alert">{{ $t(errors.get(att.key)) }}</p>
          <p v-if="readyToShare === att.key" role="status">{{ $t('readyToShare') }}</p>
        </li>
      </ul>
    </section>

    <el-image-viewer v-if="preview" :url-list="[preview.url]" @close="closePreview">
      <template #toolbar="{ actions, reset }">
        <button v-for="(symbol, action) in previewActions" :key="action" type="button" class="preview-action"
                :title="$t(action)" :aria-label="$t(action)" @keydown.space.stop
                @click="action === 'toggleSize' ? reset() : actions(action)">{{ symbol }}</button>
      </template>
      <template #viewer-error>
        <p class="preview-error" role="alert">{{ $t('previewError') }}</p>
      </template>
      <button ref="previewClose" class="preview-close" type="button" @keydown.space.stop @click="closePreview">{{ $t('closePreview') }}</button>
    </el-image-viewer>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowReactive, shallowRef, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { Icon } from '@iconify/vue';
import ShadowHtml from '@/components/shadow-html/index.vue';
import { useSettingStore } from '@/store/setting.js';
import { formatBytes, getExtName } from '@/utils/file-utils.js';
import { getIconByName } from '@/utils/icon-utils.js';
import { prepareMailHtml } from '@/utils/mail-html.js';
import { privateAttachmentBlob, safeFilename } from '@/utils/private-attachments.js';

// A fresh instance owns consent, requests and blob URLs for each message body.
const props = defineProps({ email: { type: Object, required: true } });
const { t } = useI18n();
const attachments = computed(() => (props.email.attList || []).map(att => ({
  ...att, filename: att.filename || t('unnamedAttachment'),
})));
const mail = prepareMailHtml(props.email.content, {
  r2Domain: useSettingStore().settings.r2Domain,
  apiBase: import.meta.env.VITE_BASE_URL,
});
const remoteImages = ref(false);
const inlineUrls = ref([]);
const inlineStatus = ref('');
const inlineDecodeError = ref(false);
// Callers wait in their own scope; one transfer per key serves every scope.
const loading = shallowReactive(new Set());
const scopes = new Map();
const transfers = new Map();
const inlineScope = 'inline';
const fileScope = att => 'file:' + att.key;
const errors = shallowReactive(new Map());
const files = new Map();
const preview = shallowRef(null);
const previewClose = ref(null);
const previewActions = { zoomOut: '−', zoomIn: '+', toggleSize: '⤢', anticlockwise: '↶', clockwise: '↷' };
const sharing = ref(false);
const readyToShare = ref(null);
let remainingInlineBytes = 5 * 1024 * 1024;
let disposed = false;

onMounted(loadInlineImages);
onBeforeUnmount(() => {
  disposed = true;
  for (const { controller } of transfers.values()) controller.abort();
  for (const { url } of files.values()) URL.revokeObjectURL(url);
  files.clear();
});

function settle(waiter, error, file) {
  if (!waiter.transfer.waiters.delete(waiter)) return;
  scopes.delete(waiter.scope);
  loading.delete(waiter.scope);
  if (error) waiter.reject(error);
  else waiter.resolve(file);
}

// Cancelling one scope only stops the network transfer once no scope still needs it.
function cancel(scope) {
  const waiter = scopes.get(scope);
  if (!waiter) return;
  settle(waiter, new DOMException('Cancelled', 'AbortError'));
  if (!waiter.transfer.waiters.size) waiter.transfer.controller.abort();
}

function attachment(key, scope, byteLimit = 25 * 1024 * 1024) {
  if (files.has(key)) return Promise.resolve(files.get(key));
  return new Promise((resolve, reject) => {
    cancel(scope);
    const transfer = transfers.get(key) || { controller: new AbortController(), waiters: new Set() };
    const waiter = { scope, byteLimit, resolve, reject, transfer };
    transfer.waiters.add(waiter);
    scopes.set(scope, waiter);
    loading.add(scope);
    if (!transfers.has(key)) {
      transfers.set(key, transfer);
      download(key, transfer);
    }
  });
}

async function download(key, transfer) {
  const { controller, waiters } = transfer;
  let file, failure;
  try {
    // Each scope keeps its own cap; the stream continues while any scope accepts its size.
    const blob = await privateAttachmentBlob(key, controller.signal, received => {
      for (const waiter of [...waiters]) {
        if (received > waiter.byteLimit) settle(waiter, new RangeError('Attachment limit exceeded'));
      }
      return Math.max(0, ...[...waiters].map(waiter => waiter.byteLimit));
    });
    controller.signal.throwIfAborted();
    file = { blob, url: URL.createObjectURL(blob) };
    files.set(key, file);
  } catch (error) {
    failure = error;
  } finally {
    transfers.delete(key);
  }
  for (const waiter of [...waiters]) settle(waiter, failure, file);
}

async function loadInlineImages() {
  if (!mail.inlineKeys.length || inlineStatus.value === 'loadingInlineImages') return;
  inlineStatus.value = 'loadingInlineImages';
  let failed = false;
  // Count successful transfers once, including those still visible on retry.
  for (const [index, key] of mail.inlineKeys.entries()) {
    if (inlineUrls.value[index]) continue;
    try {
      const { blob, url } = await attachment(key, inlineScope, remainingInlineBytes);
      if (disposed) return;
      // A manual request for this same object may have started with a higher cap.
      if (blob.size > remainingInlineBytes) {
        inlineStatus.value = 'inlineImageLimit';
        return;
      }
      remainingInlineBytes -= blob.size;
      inlineUrls.value[index] = url;
    } catch (error) {
      if (disposed) return;
      if (error.name === 'AbortError' || error instanceof RangeError) {
        inlineStatus.value = error.name === 'AbortError' ? 'inlineImagesCancelled' : 'inlineImageLimit';
        return;
      }
      failed = true;
    }
  }
  if (mail.inlineLimitReached) inlineStatus.value = 'inlineImageLimit';
  else inlineStatus.value = failed ? 'inlineImageError' : '';
}

function isImage(att) {
  return ['png', 'jpg', 'jpeg', 'bmp', 'gif', 'jfif', 'webp'].includes(getExtName(att.filename))
    || /^image\/(png|jpeg|bmp|gif|webp)$/i.test(att.mimeType);
}

function shareFile(att, blob) {
  return new File([blob], safeFilename(att.filename), { type: att.mimeType || blob.type });
}

function canShare(att) {
  if (!navigator.share || !navigator.canShare) return false;
  try {
    return navigator.canShare({ files: [shareFile(att, new Blob())] });
  } catch {
    return false;
  }
}

async function openAttachment(att, action, trigger) {
  const { key, filename } = att;
  const scope = fileScope(att);
  if (loading.has(scope) || (action === 'share' && sharing.value)) return;
  errors.delete(key);
  if (action === 'share') {
    sharing.value = true;
    readyToShare.value = null;
  }
  try {
    const { blob, url } = await attachment(key, scope);
    if (disposed) return;
    if (action === 'preview') {
      preview.value = { url, trigger, label: t('preview') + ': ' + filename };
    } else if (action === 'share') {
      // A slow download can outlive the user gesture required by Web Share.
      if (navigator.userActivation?.isActive === false) {
        readyToShare.value = key;
        return;
      }
      await navigator.share({ files: [shareFile(att, blob)] });
    } else {
      const link = document.createElement('a');
      link.href = url;
      link.download = safeFilename(filename);
      document.body.appendChild(link);
      link.click();
      link.remove();
    }
  } catch (error) {
    if (disposed || error.name === 'AbortError') return;
    if (error instanceof RangeError) errors.set(key, 'attachmentTooLarge');
    else errors.set(key, action === 'share' ? 'shareError' : 'attachmentError');
  } finally {
    if (action === 'share') sharing.value = false;
  }
}

// Element Plus traps focus in the viewer but does not expose it as a dialog.
watch(preview, async value => {
  if (!value) return;
  await nextTick();
  const wrapper = previewClose.value?.closest('.el-image-viewer__wrapper');
  if (!wrapper) return;
  wrapper.setAttribute('role', 'dialog');
  wrapper.setAttribute('aria-modal', 'true');
  wrapper.setAttribute('aria-label', value.label);
  wrapper.dataset.messagePreview = '';
});

function closePreview() {
  const trigger = preview.value?.trigger;
  preview.value = null;
  nextTick(() => trigger?.focus());
}
</script>

<style scoped lang="scss">
.message-body {
  margin-bottom: 24px;
  min-width: 0;
}

button {
  min-height: 36px;
  padding: 4px 10px;
  border-radius: var(--md-sys-shape-corner-full);
  color: var(--md-sys-color-primary);
  font: var(--md-sys-typescale-label-large);
  cursor: pointer;

  &:hover:not(:disabled) {
    background-color: color-mix(in srgb, currentColor 8%, transparent);
  }
  &:focus-visible {
    outline: 2px solid var(--md-sys-color-primary);
    outline-offset: 1px;
  }
  &:disabled {
    color: var(--md-sys-color-on-surface-variant);
    cursor: wait;
    opacity: .65;
  }
}

.remote-consent {
  background-color: var(--md-sys-color-secondary-container);
  color: var(--md-sys-color-on-secondary-container);
  margin: 2px 3px 12px;
  padding: 6px 16px;
}

.email-text {
  font-family: inherit;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.inline-status, .attachment-status, .attachment-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.inline-status, .attachment-status, .attachment-size {
  color: var(--md-sys-color-on-surface-variant);
}

.inline-status, .attachment-title {
  margin-bottom: 8px;
}

.attachments {
  max-width: 640px;
  margin-top: 24px;
}

.attachment-title {
  justify-content: space-between;
}

.attachment {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 12px;
  padding: 10px 12px;
  border-radius: var(--md-sys-shape-corner-medium);
  margin-bottom: 8px;
  background: var(--light-ill);

  [role=alert] {
    width: 100%;
    color: var(--md-sys-color-error);
  }
}

.attachment-info {
  flex: 1 1 240px;
  min-width: 0;
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 8px;
  overflow-wrap: anywhere;
}

.attachment-size {
  white-space: nowrap;
}

.attachment-actions {
  display: flex;
  flex-wrap: wrap;
  margin-left: auto;
}

.attachment-status {
  width: 100%;
  justify-content: space-between;
}

:deep(.el-image-viewer__close) {
  display: none;
}
.preview-action {
  min-width: 36px;
  font: 24px/1 system-ui;
  color: white;
  &:focus-visible {
    outline-color: white;
  }
}
.preview-error, .preview-close {
  background: var(--md-sys-color-surface);
  padding: 8px 16px;
}
.preview-error {
  color: var(--md-sys-color-on-surface);
}
.preview-close {
  position: absolute;
  top: 20px;
  right: 20px;
  z-index: 1;
}
</style>
