package an.antigem

import an.antigem.ui.chat.ChatScreen
import an.antigem.ui.chat.ChatViewModel
import androidx.compose.runtime.Composable
import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

// Merged from Navigation.kt
@Composable
fun MainNavigation(viewModel: ChatViewModel? = null) {
    if (viewModel != null) {
        ChatScreen(viewModel = viewModel)
    } else {
        ChatScreen()
    }
}

// Merged from NavigationKeys.kt
@Serializable data object Main : NavKey
