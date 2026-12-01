package com.omnipixel.app

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.View

/**
 * Test aid (not exported, root `am start` only): a plain pure-black full-screen page, to check the
 * island outline's "on black" mode without opening anyone's apps.
 */
class BlackTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })
        window.decorView.setBackgroundColor(Color.BLACK)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
    }
}
