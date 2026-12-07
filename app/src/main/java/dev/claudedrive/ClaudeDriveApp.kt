package dev.claudedrive

import android.app.Application

class ClaudeDriveApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Android can start the VPN by itself (Always-on VPN); the tunnel must come up then too.
        Vpn.registerAlwaysOn(this)
    }
}
