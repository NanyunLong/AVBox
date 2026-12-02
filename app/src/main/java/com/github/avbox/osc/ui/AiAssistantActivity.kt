package com.github.avbox.osc.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.github.avbox.osc.ui.page.AiAssistantPage
import com.github.avbox.osc.ui.theme.AVBoxTheme

class AiAssistantActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 丝滑跳转：从右侧滑入，返回时滑出
        overridePendingTransition(android.R.anim.slide_in_left, android.R.anim.slide_out_right)
        setContent {
            AVBoxTheme {
                AiAssistantPage(androidx.compose.foundation.layout.PaddingValues())
            }
        }
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(android.R.anim.slide_in_left, android.R.anim.slide_out_right)
    }

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, AiAssistantActivity::class.java))
        }
    }
}
