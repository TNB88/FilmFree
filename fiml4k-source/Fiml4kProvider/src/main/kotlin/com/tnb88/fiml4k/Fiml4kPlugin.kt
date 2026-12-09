package com.tnb88.fiml4k

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Fiml4kPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Fiml4kProvider())
    }
}
