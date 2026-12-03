package com.droiddeck.launcher.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.core.AppUiPrefs
import com.droiddeck.launcher.ui.AgentPage
import com.droiddeck.launcher.ui.DroidDeckTheme

/**
 * The agent's chat in a window of its own, for Quest's flat mode: opened in its own task, it is a
 * separate Horizon panel the user can move, resize and close like any other.
 */
class AgentChatActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        com.droiddeck.launcher.core.AppLanguage.applyTo(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            DroidDeckTheme(appScale = AppUiPrefs.scale(this)) {
                AgentPage(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(horizontal = 12.dp, vertical = 6.dp),
                    visible = true, startTyping = AgentHost.entries.isEmpty(),
                )
            }
        }
    }

    companion object {
        fun open(context: Context) {
            context.startActivity(
                Intent(context, AgentChatActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT),
            )
        }
    }
}
