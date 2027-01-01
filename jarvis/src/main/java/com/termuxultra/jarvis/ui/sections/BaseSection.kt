package com.termuxultra.jarvis.ui.sections

import android.view.View

interface JarvisSection {
    val tabLabel: String
    val title: String
    fun createView(): View
    fun onResume() {}
    fun onPause() {}
    fun onEmergencyStop() {}
    fun onDestroy() {}
}
