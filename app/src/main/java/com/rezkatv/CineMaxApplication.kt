package com.rezkatv

class CineMaxApplication : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        SecureCredentials.initialize(this)
    }
}
