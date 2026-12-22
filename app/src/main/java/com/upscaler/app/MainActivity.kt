package com.upscaler.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.upscaler.app.ui.photo.PhotoUpscaleScreen
import com.upscaler.app.ui.theme.UpscalerTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            UpscalerTheme {
                UpscalerApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpscalerApp() {
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Upscaler") })
        }
    ) { innerPadding ->
        PhotoUpscaleScreen(modifier = Modifier.padding(innerPadding))
    }
}
