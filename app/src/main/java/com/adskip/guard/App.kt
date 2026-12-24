package com.adskip.guard

import android.app.Application
import com.adskip.guard.core.Logs
import com.adskip.guard.core.RuleStore

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Logs.init(this)
        // 预热配置单例，后续服务/界面共用同一份内存缓存
        RuleStore.get(this)
        Logs.i("应用进程启动")
    }
}
