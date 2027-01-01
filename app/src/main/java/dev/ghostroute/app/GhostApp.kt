package dev.ghostroute.app

import android.app.Application
import android.os.Build
import android.webkit.WebView
import dev.ghostroute.app.net.RotationController

class GhostApp : Application() {

    override fun onCreate() {
        super.onCreate()
        RotationController.init(this)
        RotationController.bootstrap()

        // Give each identity its own WebView storage namespace. Must happen before the first
        // WebView is created; a process restart picks up a rotated identity directory.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val id = RotationController.store().activeProfileId
            if (id.isNotBlank()) {
                val suffix = "id_" + id.replace("-", "").take(12)
                runCatching { WebView.setDataDirectorySuffix(suffix) }
            }
        }
    }
}
