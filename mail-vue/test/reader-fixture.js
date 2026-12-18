import { createApp } from 'vue';
import { createPinia, setActivePinia } from 'pinia';
import { routerKey, routeLocationKey } from 'vue-router';
import ElementPlus, { ElMessage } from 'element-plus';
import 'element-plus/dist/index.css';
import '@/style.css';
import '@/icons/index.js';
import i18n from '@/i18n/index.js';
import perm from '@/perm/perm.js';
import { useSettingStore } from '@/store/setting.js';
import { useEmailStore } from '@/store/email.js';
import { useUserStore } from '@/store/user.js';
import { useAccountStore } from '@/store/account.js';

const pinia = createPinia();
setActivePinia(pinia);
localStorage.setItem('token', 'fixture-jwt');
const setting = useSettingStore();
setting.lang = i18n.global.locale.value = 'en';
setting.settings.r2Domain = 'https://storage.example/';
useUserStore().user = { email: 'reader@mail.example', permKeys: ['*'] };
const store = useEmailStore();
let nextId = 0;

window.readMessage = data => {
  store.contentData.email = {
    emailId: ++nextId,
    subject: 'Schedule',
    name: 'Calendar',
    sendEmail: 'calendar@mail.example',
    recipient: '[{"address":"reader@mail.example"}]',
    createTime: '2026-01-01 10:00:00',
    attList: [],
    ...data,
  };
};
window.changeAccount = () => useAccountStore().currentAccountId++;
window.replaceBody = content => { store.contentData.email.content = content; };
window.readMessage({ text: 'Ready' });
const compose = location.pathname === '/compose';
if (compose) {
  // Only the file picker is exercised. Keep editor scripts and account APIs offline.
  window.tinymce = {
    init({ setup }) {
      setup({ on() {}, focus() {}, destroy() {}, setContent() {}, getContent: () => '' });
    },
  };
}
const login = location.pathname === '/login';
if (login) {
  localStorage.removeItem('token');
  window.ElMessage = ElMessage;
  setting.applyWebsiteConfig({
    register: 0, loginDomain: 0, domainList: ['@example.com', '@mail.example'], regKey: 0,
    oauthProviders: [{ provider: 'github', name: 'Sign in with GitHub' }],
  });
}
const view = login ? await import('@/views/login/index.vue') :
  compose ? await import('@/layout/write/index.vue') : await import('@/views/content/index.vue');
const app = createApp(view.default);
app.use(pinia).use(i18n).use(ElementPlus).directive('perm', perm);
app.provide(routerKey, { back() {} });
app.provide(routeLocationKey, { query: {} });
const component = app.mount('#app');
if (compose) component.openDraft({ subject: 'Draft', receiveEmail: [], attachments: [] });
