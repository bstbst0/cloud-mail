import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createPinia } from 'pinia'
import { hasSiteNotice, useSettingStore } from '../src/store/setting.js'

test('partial website configuration has a title and no empty announcement', () => {
  const store = useSettingStore(createPinia())
  for (const title of [undefined, null, '', '   ']) {
    store.applyWebsiteConfig({ title, domainList: ['@example.com'] })
    assert.equal(store.settings.title, 'Cloud Mail')
    assert.equal(store.settings.loginOpacity, 0.88)
    assert.equal(store.settings.loginDomain, 1)
    assert.equal(store.settings.manyEmail, 0)
    assert.deepEqual(store.settings.oauthProviders, [])
    assert.equal(store.settings.noticeWidth, 340)
    assert.deepEqual(store.domainList, ['@example.com'])
    assert.equal(hasSiteNotice(store.settings), false)
  }
  assert.equal(hasSiteNotice({ notice: 0, noticeContent: '  ' }), false)
})

test('partial or refreshed configuration keeps valid values and clears previous site settings', () => {
  const store = useSettingStore(createPinia())
  for (const loginOpacity of [0, 0.42, 1]) {
    store.applyWebsiteConfig({
      loginOpacity, loginDomain: 0, domainList: ['@example.com'], manyEmail: 1,
      notice: 0, noticeContent: 'Test notice', noticeWidth: 440, oauthProviders: [{ provider: 'github' }]
    })
    assert.equal(store.settings.loginOpacity, loginOpacity)
    assert.equal(store.settings.loginDomain, 0)
    assert.equal(store.settings.manyEmail, 1)
    assert.equal(store.settings.noticeWidth, 440)
    assert.equal(store.settings.oauthProviders.length, 1)
  }
  for (const loginOpacity of [undefined, null, -1, 2, 'bad']) {
    store.applyWebsiteConfig({ loginOpacity, loginDomain: 0, oauthProviders: null })
    assert.equal(store.settings.loginOpacity, 0.88)
    assert.equal(store.settings.loginDomain, 1)
    assert.deepEqual(store.settings.oauthProviders, [])
    assert.deepEqual(store.domainList, [])
    assert.equal(hasSiteNotice(store.settings), false)
  }
})

test('custom titles and enabled announcements survive initialization', () => {
  const store = useSettingStore(createPinia())
  store.applyWebsiteConfig({ title: 'Team mail', notice: 0, noticeContent: 'Maintenance' })
  assert.equal(store.settings.title, 'Team mail')
  assert.equal(hasSiteNotice(store.settings), true)
  assert.equal(hasSiteNotice({ notice: 0, noticeTitle: 'Maintenance' }), true)
  assert.equal(hasSiteNotice({ notice: 1, noticeContent: 'Maintenance' }), false)
})
