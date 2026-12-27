package dev.homeagent.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle

class HomeAgentApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) {
                started++
                container.visible.value = true
            }

            override fun onActivityStopped(activity: Activity) {
                started--
                container.visible.value = started > 0
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}

val Context.container: AppContainer get() = (applicationContext as HomeAgentApp).container
