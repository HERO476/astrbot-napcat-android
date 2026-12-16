package io.github.hero476.astrbot

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import io.github.hero476.astrbot.core.design.AstrBotTheme
import io.github.hero476.astrbot.feature.home.HomeRoute

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val runtime = (application as MobileApp).runtime
        setContent {
            AstrBotTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    HomeRoute(runtime = runtime)
                }
            }
        }
    }
}
