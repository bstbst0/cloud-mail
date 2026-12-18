<template>
  <div class="message-body">
    <button v-if="mail.hasRemoteImages && !remoteImages" class="remote-consent" type="button"
            @click="remoteImages = true">{{ $t('loadRemoteImages') }}</button>

    <div v-if="inlineStatus" class="inline-status">
      <span role="status">{{ $t(inlineStatus) }}</span>
      <button v-if="inlineStatus === 'loadingInlineImages'" type="button" @click="cancel(inlineKey)">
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
                    :aria-label="$t('preview') + ': ' + att.filename" :disabled="pending.has(att.key)"
                    @click="openAttachment(att, 'preview', $event.currentTarget)">{{ $t('preview') }}</button>
            <button class="attachment-download" type="button" :aria-label="$t('download') + ': ' + att.filename"
                    :disabled="pending.has(att.key)" @click="openAttachment(att, 'download')">{{ $t('download') }}</button>
            <button v-if="canShare(att)" type="button" :aria-label="$t('share') + ': ' + att.filename"
                    :disabled="pending.has(att.key) || sharing" @click="openAttachment(att, 'share')">{{ $t('share') }}</button>
          </div>
          <div v-if="pending.has(att.key)" class="attachment-status">
            <span role="status">{{ $t('loadingAttachment') }}</span>
            <button type="button" :aria-label="$t('cancel') + ': ' + att.filename" @click="cancel(att.key)">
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
      <button class="preview-close" type="button" @keydown.space.stop @click="closePreview">{{ $t('closePreview') }}</button>
    </el-image-viewer>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowReactive, shallowRef } from 'vue';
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
const pending = shallowReactive(new Map());
const errors = shallowReactive(new Map());
const files = new Map();
const preview = shallowRef(null);
const previewActions = { zoomOut: '−', zoomIn: '+', toggleSize: '⤢', anticlockwise: '↶', clockwise: '↷' };
const sharing = ref(false);
const readyToShare = ref(null);
let remainingInlineBytes = 5 * 1024 * 1024;
let inlineKey;
let disposed = false;

onMounted(loadInlineImages);
onBeforeUnmount(() => {
  disposed = true;
  for (const { controller } of pending.values()) controller.abort();
  for (const { url } of files.values()) URL.revokeObjectURL(url);
  files.clear();
});

function cancel(key) {
  pending.get(key)?.controller.abort();
}

async function attachment(key, byteLimit) {
  if (files.has(key)) return files.get(key);
  if (pending.has(key)) return pending.get(key).promise;
  const controller = new AbortController();
  const promise = privateAttachmentBlob(key, controller.signal, byteLimit).then(blob => {
    controller.signal.throwIfAborted();
    const file = { blob, url: URL.createObjectURL(blob) };
    files.set(key, file);
    return file;
  }).finally(() => pending.delete(key));
  pending.set(key, { controller, promise });
  return promise;
}

async function loadInlineImages() {
  if (!mail.inlineKeys.length || inlineStatus.value === 'loadingInlineImages') return;
  inlineStatus.value = 'loadingInlineImages';
  let failed = false;
  // Count successful transfers once, including those still visible on retry.
  for (const [index, key] of mail.inlineKeys.entries()) {
    if (inlineUrls.value[index]) continue;
    inlineKey = key;
    try {
      const { blob, url } = await attachment(key, remainingInlineBytes);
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
  if (pending.has(key) || (action === 'share' && sharing.value)) return;
  errors.delete(key);
  if (action === 'share') {
    sharing.value = true;
    readyToShare.value = null;
  }
  try {
    const { blob, url } = await attachment(key);
    if (disposed) return;
    if (action === 'preview') {
      preview.value = { url, trigger };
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
