package com.slalglel.citadelsweeperwear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

class MainActivity : ComponentActivity() {
    private lateinit var gameView: CitadelWatchView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gameView = CitadelWatchView(this)
        setContentView(gameView)
        gameView.requestFocus()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!gameView.handleBack()) {
                    finish()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        gameView.onHostResume()
        gameView.requestFocus()
    }

    override fun onPause() {
        gameView.onHostPause()
        super.onPause()
    }

    override fun onDestroy() {
        gameView.onHostDestroy()
        super.onDestroy()
    }
}
