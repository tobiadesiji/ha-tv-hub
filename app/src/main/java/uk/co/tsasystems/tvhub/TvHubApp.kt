package uk.co.tsasystems.tvhub

import android.app.Application
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.service.HubService

class TvHubApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        LauncherConfigStore.load()
        HubService.start(this)
    }
}
