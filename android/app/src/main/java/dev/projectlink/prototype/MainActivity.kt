package dev.projectlink.prototype

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.projectlink.prototype.identity.LocalIdentityBootstrap
import dev.projectlink.prototype.nearby.NearbyConnectionsAdapter
import dev.projectlink.prototype.state.PrototypeViewModel
import dev.projectlink.prototype.ui.PrototypeApp
import dev.projectlink.prototype.ui.theme.ProjectLinkPrototypeTheme

class MainActivity : ComponentActivity() {

    private val viewModel: PrototypeViewModel by lazy {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val adapter = NearbyConnectionsAdapter(applicationContext)
                val identityBootstrap = LocalIdentityBootstrap.createAndroid(applicationContext)
                return PrototypeViewModel(
                    transport = adapter,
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
