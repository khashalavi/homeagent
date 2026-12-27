package dev.homeagent.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.homeagent.app.service.HubService
import dev.homeagent.app.ui.HomeAgentTheme
import dev.homeagent.app.ui.HubScreen
import dev.homeagent.app.ui.HubViewModel

class MainActivity : ComponentActivity() {
    private val model: HubViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { HomeAgentTheme { HubScreen(model) } }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        container.router.refresh()
        HubService.start(this)
    }

    private fun handle(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_TALK, false)) model.requestTalk()
    }

    companion object {
        const val EXTRA_TALK = "talk"
    }
}
