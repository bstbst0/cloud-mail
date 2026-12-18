import { defineStore } from 'pinia'

export function hasSiteNotice(settings) {
    if (settings.notice !== 0) return false
    return [settings.noticeTitle, settings.noticeContent].some(value =>
        typeof value === 'string' && value.trim().length > 0
    )
}

export const useSettingStore = defineStore('setting', {
    state: () => ({
        domainList: [],
        settings: {
            r2Domain: '',
            loginOpacity: 1.00,
            oauthProviders: [],
        },
        lang: '',
    }),
    actions: {
        applyWebsiteConfig(config) {
            const title = typeof config.title === 'string' ? config.title.trim() : ''
            this.settings = { ...config, title: title || 'Cloud Mail' }
            this.domainList = config.domainList
        }
    }
})
