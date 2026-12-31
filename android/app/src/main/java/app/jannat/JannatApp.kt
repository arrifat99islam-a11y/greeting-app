package app.jannat

import android.app.Application
import app.jannat.core.Prefs
import app.jannat.rtc.RtcContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class JannatApp : Application() {
    lateinit var prefs: Prefs
        private set

    /** Created lazily so a cold start of the entry screen never loads native WebRTC. */
    val rtc: RtcContext by lazy { RtcContext(this) }

    /** Lives as long as the process; used for fire-and-forget work such as the final "bye". */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
    }

    companion object {
        lateinit var instance: JannatApp
            private set
    }
}
