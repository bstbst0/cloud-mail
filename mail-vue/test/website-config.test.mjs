import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createPinia } from 'pinia'
import { hasSiteNotice, useSettingStore } from '../src/store/setting.js'

test('partial website configuration has a title and no empty announcement', () => {
  const store = useSettingStore(createPinia())
  for (const title of [undefined, null, '', '   ']) {
    store.applyWebsiteConfig({ title, domainList: ['@example.com'] })
    assert.equal(store.settings.title, 'Cloud Mail')
    assert.deepEqual(store.domainList, ['@example.com'])
    assert.equal(hasSiteNotice(store.settings), false)
  }
  assert.equal(hasSiteNotice({ notice: 0, noticeContent: '  ' }), false)
})

test('custom titles and enabled announcements survive initialization', () => {
  const store = useSettingStore(createPinia())
  store.applyWebsiteConfig({ title: 'Team mail', notice: 0, noticeContent: 'Maintenance' })
  assert.equal(store.settings.title, 'Team mail')
  assert.equal(hasSiteNotice(store.settings), true)
  assert.equal(hasSiteNotice({ notice: 0, noticeTitle: 'Maintenance' }), true)
  assert.equal(hasSiteNotice({ notice: 1, noticeContent: 'Maintenance' }), false)
})
