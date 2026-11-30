package ru.liftzip.mail

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SenderAvatarDeviceTest {
    @get:Rule val rule=createComposeRule()

    @Test fun everyThemeKeepsReadableInitialsAndOneUnreadMarker() {
        val style=mutableStateOf(MailStyle.STANDARD)
        val night=mutableStateOf(false)
        rule.setContent {
            val configuration=Configuration(LocalConfiguration.current).apply {
                uiMode=(uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    (if(night.value)Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                MailTheme(style.value) {
                    Column {
                        Box(Modifier.size(52.dp)) {
                            SenderAvatar("Анна Иванова","anna@example.com",true,MaterialTheme.colorScheme.surface,null)
                        }
                        Box(Modifier.size(52.dp)) {
                            SenderAvatar("Почта России","post@example.com",false,MaterialTheme.colorScheme.surface,null)
                        }
                    }
                }
            }
        }
        for(dark in listOf(false,true))for(selected in MailStyle.entries) {
            rule.runOnIdle{night.value=dark;style.value=selected}
            rule.onNodeWithText("АИ").assertIsDisplayed()
            rule.onNodeWithText("ПР").assertIsDisplayed()
            rule.onAllNodesWithTag("sender-avatar",useUnmergedTree=true).assertCountEquals(2)
            rule.onAllNodesWithTag("unread-avatar-dot",useUnmergedTree=true).assertCountEquals(1)
            val avatars=rule.onAllNodesWithTag("sender-avatar",useUnmergedTree=true).fetchSemanticsNodes()
            assertEquals(avatars[0].boundsInRoot.width,avatars[1].boundsInRoot.width,1f)
        }
    }
}
