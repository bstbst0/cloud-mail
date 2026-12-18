<template>
  <div ref="box" class="box">
    <div class="header-actions">
      <button type="button" class="back-btn" :aria-label="$t('back')" @click="handleBack">
        <Icon icon="material-symbols-light:arrow-back-ios-new" width="20" height="20"/>
      </button>
      <div v-if="email" class="action-pills">
        <button type="button" class="pill pill-tonal" v-perm="'email:delete'" @click="handleDelete">
          <Icon icon="material-symbols:delete-outline-rounded" width="18" height="18"/>
          <span>{{ $t('delete') }}</span>
        </button>
        <button v-if="emailStore.contentData.showStar" type="button" class="pill" :aria-pressed="!!email.isStar"
                :class="email.isStar ? 'pill-filled' : 'pill-outlined'" @click="changeStar">
          <Icon :icon="email.isStar ? 'fluent-color:star-16' : 'solar:star-line-duotone'" width="18" height="18"/>
          <span>{{ email.isStar ? $t('starred') : $t('star') }}</span>
        </button>
      </div>
    </div>
    <el-scrollbar v-if="email" class="scrollbar">
      <div class="container">
        <div class="email-title">
          {{ email.subject || $t('noSubject') }}
        </div>
        <div class="content">
          <div class="email-info">
            <div>
              <div class="send"><span class="send-source">{{$t('from')}}</span>
                <div class="send-name">
                  <span class="send-name-title">{{ email.name }}</span>
                  <span>&lt;{{ email.sendEmail }}&gt;</span>
                </div>
              </div>
              <div class="receive"><span class="source">{{$t('recipient')}}</span><span class="receive-email">{{ formatRecipients(email.recipient) }}</span></div>
              <div class="date">
                <div>{{ formatDetailDate(email.createTime) }}</div>
              </div>
            </div>
            <el-alert v-if="email.status === 3" :closable="false" :title="toMessage(email.message)" class="email-msg" type="error" show-icon />
            <el-alert v-if="email.status === 4" :closable="false" :title="$t('complained')" class="email-msg" type="warning" show-icon />
            <el-alert v-if="email.status === 5" :closable="false" :title="$t('delayed')" class="email-msg" type="warning" show-icon />
          </div>
          <MessageBody :key="bodyVersion" :email="email" />
        </div>
      </div>
    </el-scrollbar>
    <p v-else ref="emptyStatus" class="container" role="status" tabindex="-1">{{ $t('noMessagesFound') }}</p>
    <div class="bottom-actions" v-if="email && emailStore.contentData.showReply" v-perm="'email:send'">
      <button type="button" class="pill pill-tonal" @click="uiStore.writerRef.openReply(email)">
        <Icon icon="la:reply" width="18" height="18"/>
        <span>{{ $t('reply') }}</span>
      </button>
      <button type="button" class="pill pill-tonal" @click="uiStore.writerRef.openForward(email)">
        <Icon icon="la:reply" flip="horizontal" width="18" height="18"/>
        <span>{{ $t('forward') }}</span>
      </button>
    </div>
  </div>
</template>
<script setup>
import MessageBody from './MessageBody.vue'
import {computed, nextTick, ref, watch, onUnmounted} from "vue";
import {useRouter} from 'vue-router'
import {ElMessage, ElMessageBox} from 'element-plus'
import {emailDelete, emailRead} from "@/request/email.js";
import {Icon} from "@iconify/vue";
import '@/icons/index.js'
import {useEmailStore} from "@/store/email.js";
import {useAccountStore} from "@/store/account.js";
import {formatDetailDate} from "@/utils/day.js";
import {starAdd, starCancel} from "@/request/star.js";
import {allEmailDelete} from "@/request/all-email.js";
import {useUiStore} from "@/store/ui.js";
import {useI18n} from "vue-i18n";
import {EmailUnreadEnum} from "@/enums/email-enum.js";

const uiStore = useUiStore();
const accountStore = useAccountStore();
const emailStore = useEmailStore();
const router = useRouter()
const initialAccountId = accountStore.currentAccountId
const email = computed(() => accountStore.currentAccountId === initialAccountId ? emailStore.contentData.email : null)
const bodyVersion = ref(0)
const box = ref(null)
const emptyStatus = ref(null)
const { t } = useI18n()

// The reader and its preview disappear for another account. Keep keyboard focus in
// the main region, which outlives this route, instead of letting it fall to <body>.
watch(() => accountStore.currentAccountId, () => {
  const active = document.activeElement
  const hadFocus = box.value?.contains(active) || !!active?.closest?.('[data-message-preview]')
  handleBack()
  if (hadFocus) {
    nextTick(() => (document.getElementById('main-content') || emptyStatus.value)?.focus({ preventScroll: true }))
  }
})

// Revoke consent on a new selection or a refreshed HTML body, even if the ID is reused.
watch([email, () => email.value?.emailId, () => email.value?.content], () => {
  bodyVersion.value++
})

watch(email, message => {
  if (message && emailStore.contentData.showUnread && message.unread === EmailUnreadEnum.UNREAD) {
    message.unread = EmailUnreadEnum.READ;
    emailRead([message.emailId]);
  }
}, { immediate: true })

onUnmounted(() => {
  emailStore.contentData.showUnread = false;
})

function toMessage(message) {
  if (!message) return '';
  try { return JSON.parse(message).message || message; }
  catch { return message; }
}

function formatRecipients(recipient) {
  try {
    const recipients = typeof recipient === 'string' ? JSON.parse(recipient) : recipient;
    return recipients.map(item => item.address).join(', ') || t('noRecipient');
  } catch {
    return t('noRecipient');
  }
}

function changeStar() {
  const message = email.value
  if (message.isStar) {
    message.isStar = 0;
    starCancel(message.emailId).then(() => {
      message.isStar = 0;
      emailStore.cancelStarEmailId = message.emailId
      setTimeout(() => emailStore.cancelStarEmailId = 0)
      emailStore.starScroll?.deleteEmail([message.emailId])
    }).catch((e) => {
      console.error(e)
      message.isStar = 1;
    })
  } else {
    message.isStar = 1;
    starAdd(message.emailId).then(() => {
      message.isStar = 1;
      emailStore.addStarEmailId = message.emailId
      setTimeout(() => emailStore.addStarEmailId = 0)
      emailStore.starScroll?.addItem(message)
    }).catch((e) => {
      console.error(e)
      message.isStar = 0;
    })
  }
}

const handleBack = () => {
  router.back()
}

const handleDelete = () => {
  const message = email.value
  ElMessageBox.confirm(t('delEmailConfirm'), {
    confirmButtonText: t('confirm'),
    cancelButtonText: t('cancel'),
    type: 'warning'
  }).then(() => {
    if (message !== email.value) return
    if (emailStore.contentData.delType === 'logic') {
      emailDelete(message.emailId).then(() => {
        ElMessage({
          message: t('delSuccessMsg'),
          type: 'success',
          plain: true,
        })
        emailStore.deleteIds = [message.emailId]
      })
    } else  {

      allEmailDelete(message.emailId).then(() => {
        ElMessage({
          message: t('delSuccessMsg'),
          type: 'success',
          plain: true,
        })
        emailStore.deleteIds = [message.emailId]
      })
    }

    router.back()
  })
}
</script>
<style scoped lang="scss">
button:focus-visible {
  outline: 2px solid var(--md-sys-color-primary);
  outline-offset: 2px;
}

.box {
  height: 100%;
  overflow: hidden;
  display: grid;
  grid-template-rows: auto 1fr auto;
}

.header-actions {
  padding: 8px 12px;
  display: flex;
  align-items: center;
  gap: 8px;
  box-shadow: var(--header-actions-border);

  .back-btn {
    width: 40px;
    height: 40px;
    display: flex;
    align-items: center;
    justify-content: center;
    border-radius: var(--md-sys-shape-corner-full);
    cursor: pointer;
    color: var(--md-sys-color-on-surface);
    transition: background var(--md-sys-motion-duration-short3) var(--md-sys-motion-easing-standard);
    flex-shrink: 0;

    &:hover {
      background: color-mix(in srgb, var(--md-sys-color-on-surface) 8%, transparent);
    }
  }

  .action-pills {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }

  .pill {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 36px;
    padding: 0 16px 0 12px;
    border-radius: var(--md-sys-shape-corner-full);
    cursor: pointer;
    font: var(--md-sys-typescale-label-large);
    white-space: nowrap;
    transition: all var(--md-sys-motion-duration-short4) var(--md-sys-motion-easing-standard);
    user-select: none;
  }

  .pill-tonal {
    background: var(--md-sys-color-secondary-container);
    color: var(--md-sys-color-on-secondary-container);

    &:hover {
      box-shadow: var(--md-sys-elevation-1);
      background: color-mix(in srgb, var(--md-sys-color-on-secondary-container) 8%, var(--md-sys-color-secondary-container));
    }

    &:active {
      box-shadow: none;
    }
  }

  .pill-outlined {
    background: transparent;
    color: var(--md-sys-color-on-surface-variant);
    border: 1px solid var(--md-sys-color-outline);

    &:hover {
      background: color-mix(in srgb, var(--md-sys-color-on-surface-variant) 8%, transparent);
    }
  }

  .pill-filled {
    background: var(--md-sys-color-primary);
    color: var(--md-sys-color-on-primary);

    &:hover {
      box-shadow: var(--md-sys-elevation-1);
      opacity: 0.92;
    }

    &:active {
      box-shadow: none;
    }
  }
}


.bottom-actions {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 12px 16px;
  background: var(--md-sys-color-surface-container);
  border-top: 1px solid var(--md-sys-color-outline-variant);

  .pill {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 40px;
    padding: 0 24px 0 16px;
    border-radius: var(--md-sys-shape-corner-full);
    cursor: pointer;
    font: var(--md-sys-typescale-label-large);
    white-space: nowrap;
    transition: all var(--md-sys-motion-duration-short4) var(--md-sys-motion-easing-standard);
    user-select: none;
    flex: 1;
    max-width: 240px;
    justify-content: center;
  }

  .pill-tonal {
    background: var(--md-sys-color-secondary-container);
    color: var(--md-sys-color-on-secondary-container);

    &:hover {
      box-shadow: var(--md-sys-elevation-1);
      background: color-mix(in srgb, var(--md-sys-color-on-secondary-container) 8%, var(--md-sys-color-secondary-container));
    }

    &:active {
      box-shadow: none;
    }
  }
}

.scrollbar {
  height: 100%;
  width: 100%;
}

.container {
  overflow-wrap: anywhere;
  font-size: 14px;
  padding-left: 20px;
  padding-right: 20px;
  padding-top: 10px;
  @media (max-width: 1023px) {
    padding-left: 15px;
    padding-right: 15px;
  }

  .email-title {
    font: var(--md-sys-typescale-headline-small);
    font-weight: 600;
    margin-bottom: 16px;
    color: var(--md-sys-color-on-surface);
  }

  .content {
    display: flex;
    flex-direction: column;

    .email-info {

      border-bottom: 1px solid var(--light-border-color);
      margin-bottom: 20px;
      padding-bottom: 8px;
      @media (max-width: 1024px) {
        margin-bottom: 15px;
      }
      .date {
        color: var(--regular-text-color);
        margin-bottom: 6px;
      }

      .email-msg {
        max-width: 400px;
        width: fit-content;
        margin-bottom: 15px;
      }

      .send {
        display: flex;
        margin-bottom: 6px;

        .send-name {
          color: var(--regular-text-color);
          display: flex;
          flex-wrap: wrap;
        }

        .send-name-title {
          padding-right: 5px;
        }
      }

      .receive {
        margin-bottom: 6px;
        display: flex;
        .receive-email {
          max-width: 700px;
          word-break: break-word;
        }
        span:nth-child(2) {
          color: var(--regular-text-color);
        }
      }

      .send-source {
        white-space: nowrap;
        font-weight: bold;
        padding-right: 10px;
      }

      .source {
        white-space: nowrap;
        font-weight: bold;
        padding-right: 10px;
      }
    }
  }
}
</style>
