package com.cloudmail.app
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.res.painterResource
import com.cloudmail.app.presentation.App
fun main() = application {
    val platform = remember { DesktopPlatform() }
    val viewModel = remember(platform) { MailViewModel(platform) }
    DisposableEffect(viewModel, platform) {
        onDispose {
            try {
                viewModel.dispose()
            } finally {
                platform.close()
            }
        }
    }
    Window(onCloseRequest = ::exitApplication, title = "Cloud Mail", icon = painterResource("cloud-mail.png")) { App(viewModel) }
}
