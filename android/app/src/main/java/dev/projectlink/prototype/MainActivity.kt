package dev.projectlink.prototype

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.projectlink.prototype.identity.LocalIdentityBootstrap
import dev.projectlink.prototype.nearby.NearbyConnectionsAdapter
import dev.projectlink.prototype.state.PrototypeViewModel
import dev.projectlink.prototype.state.SessionController
import dev.projectlink.prototype.ui.PrototypeApp
import dev.projectlink.prototype.ui.theme.ProjectLinkPrototypeTheme

/**
 * Temporary Phase 1 process-scoped holder ensuring a single [NearbyConnectionsAdapter] and
 * [SessionController] survive Activity / ViewModel recreation.
 *
 * Holds only `applicationContext` (never an Activity).
 *
 * Known Phase 1 limitation (to be resolved in Phase 2 `LinkSessionService`):
 * - Checks `!existing.isClosedOrClosing` to avoid handing out a controller whose shutdown has been
 *   requested, though it still creates a new controller on demand without an ongoing notification
 *   or formal foreground-service lifecycle.
 * - When `LinkSessionService` becomes the sole owner, remove this object completely: the service
 *   will own creation, ongoing notification, explicit Disconnect, safe `onTaskRemoved()`,
 *   `START_NOT_STICKY` (no auto-reconnect), and calling `SessionController.close()` in `onDestroy()`.
 */
internal object PrototypeSessionOwner {
    @Volatile
    private var controller: SessionController? = null

    fun getOrCreate(context: Context): SessionController {
        val existing = controller
        if (existing != null && !existing.isClosedOrClosing) {
            return existing
        }
        return synchronized(this) {
            val rechecked = controller
            if (rechecked != null && !rechecked.isClosedOrClosing) {
                rechecked
            } else {
                val adapter = NearbyConnectionsAdapter(context.applicationContext)
                SessionController(transport = adapter).also { created ->
                    controller = created
                }
            }
        }
    }
}

class MainActivity : ComponentActivity() {

    private val viewModel: PrototypeViewModel by lazy {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val sessionController = PrototypeSessionOwner.getOrCreate(applicationContext)
                val identityBootstrap = LocalIdentityBootstrap.createAndroid(applicationContext)
                return PrototypeViewModel(
                    sessionController = sessionController,
                    identityBootstrap = identityBootstrap,
                ) as T
            }
        }
        ViewModelProvider(this, factory)[PrototypeViewModel::class.java]
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ProjectLinkPrototypeTheme {
                PrototypeApp(viewModel = viewModel)
            }
        }
    }
}