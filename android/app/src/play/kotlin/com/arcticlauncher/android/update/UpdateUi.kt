package com.arcticlauncher.android.update

import android.app.Activity
import android.content.Context
import android.widget.LinearLayout

/** The "play" flavor has no updater: the store updates the app. */
object UpdateUi {
    fun checkOnLaunch(activity: Activity) {}
    fun onResume(activity: Activity) {}
    fun addCard(context: Context, content: LinearLayout, version: String) {}
}
