package io.github.u1010628593.tokenmonitor

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.u1010628593.tokenmonitor.ui.RemoteApp
import io.github.u1010628593.tokenmonitor.ui.RemoteViewModel
import io.github.u1010628593.tokenmonitor.ui.RemoteViewModelFactory

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val repository = (application as TokenMonitorApp).repository
        setContent {
            val model: RemoteViewModel = viewModel(factory = RemoteViewModelFactory(repository))
            RemoteApp(model)
        }
    }
}
