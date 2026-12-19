<template>
  <iframe ref="frame" class="content-html" :title="$t('emailContent')" sandbox="allow-same-origin"
          referrerpolicy="no-referrer" :srcdoc="source" @load="loaded" />
</template>
<script setup>
import { computed, ref, watch, onUnmounted } from 'vue';
import { mailDocument } from '@/utils/mail-html.js';
const props = defineProps({
  html: { type: [String, Object], required: true },
  remoteImages: { type: Boolean, default: false },
  inlineUrls: { type: Array, default: () => [] },
});
const emit = defineEmits(['inline-error']);
const frame = ref(null);
const source = computed(() => mailDocument(props.html, props.remoteImages));
let observer;

// Hydrate only the slots created by the allowlist. Updating srcdoc for each
// authorized blob would also reload every consented external image.
function applyInlineImages() {
  const body = frame.value?.contentDocument?.body;
  if (!body) return;
  for (const image of body.querySelectorAll('img[data-inline]')) {
    const url = props.inlineUrls[image.dataset.inline];
    if (!url?.startsWith('blob:') || image.src === url) continue;
    // Images can be applied before the iframe load event, so observe each one directly.
    image.addEventListener('error', () => emit('inline-error'), { once: true });
    image.src = url;
  }
}
watch(() => props.inlineUrls, applyInlineImages, { deep: true });

function loaded() {
  observer?.disconnect();
  const body = frame.value?.contentDocument?.body;
  if (!body) return;
  applyInlineImages();
  const resize = () => { if (frame.value) frame.value.style.height = `${Math.max(80, body.scrollHeight + 16)}px`; };
  observer = new ResizeObserver(resize); observer.observe(body); resize();
  body.addEventListener('click', event => {
    const link = event.target.closest('a');
    if (!link) return;
    event.preventDefault();
    if (link.href && /^https?:\/\//i.test(link.href)) window.open(link.href, '_blank', 'noopener,noreferrer');
  });
}
onUnmounted(() => observer?.disconnect());
</script>
<style scoped>
.content-html { border: 0; display: block; width: 100%; min-height: 80px; background: white; border-radius: 6px; }
</style>
