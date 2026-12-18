import { defineStore } from 'pinia'

function websiteDefaults() {
    return {
        title: 'Cloud Mail',
        r2Domain: '',
        loginOpacity: 0.88,
        // Older sites without a domain selector accept the entire address.
        loginDomain: 1,
        manyEmail: 0,
        oauthProviders: [],
        notice: 1,
        noticeTitle: '',
        noticeContent: '',
        noticeType: 'none',
        noticeDuration: 0,
        noticePosition: 'top-right',
        noticeOffset: 0,
        noticeWidth: 340,
    }
}

export function hasSiteNotice(settings) {
    if (settings.notice !== 0) return false
    return [settings.noticeTitle, settings.noticeContent].some(value =>
        typeof value === 'string' && value.trim().length > 0
    )
}

export const useSettingStore = defineStore('setting', {
    state: () => ({
        domainList: [],
        settings: websiteDefaults(),
        lang: '',
    }),
    actions: {
        applyWebsiteConfig(config = {}) {
            const defaults = websiteDefaults()
            const title = typeof config.title === 'string' ? config.title.trim() : ''
            const opacity = config.loginOpacity
            this.domainList = Array.isArray(config.domainList) ? config.domainList : []
            this.settings = {
                ...defaults,
                ...config,
                title: title || defaults.title,
                loginOpacity: Number.isFinite(opacity) && opacity >= 0 && opacity <= 1 ? opacity : defaults.loginOpacity,
                loginDomain: this.domainList.length && config.loginDomain === 0 ? 0 : 1,
                oauthProviders: Array.isArray(config.oauthProviders) ? config.oauthProviders : [],
            }
        }
    }
})
