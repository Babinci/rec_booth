package app.booth

import android.app.Application

class BoothApp : Application() {
    lateinit var studio: Studio
        private set

    override fun onCreate() {
        super.onCreate()
        studio = Studio(this)
    }
}
