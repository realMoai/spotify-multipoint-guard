package realmoai.multipointguard

import android.app.Application
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet

class GuardApp : Application(), XposedServiceHelper.OnServiceListener {

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    override fun onCreate() {
        super.onCreate()
        XposedServiceHelper.registerListener(this)
    }

    override fun onServiceBind(service: XposedService) {
        currentService = service
        dispatchState(service)
    }

    override fun onServiceDied(service: XposedService) {
        currentService = null
        dispatchState(null)
    }

    companion object {
        @Volatile
        var currentService: XposedService? = null
            private set

        private val listeners = CopyOnWriteArraySet<ServiceStateListener>()

        fun addServiceStateListener(listener: ServiceStateListener) {
            listeners.add(listener)
            listener.onServiceStateChanged(currentService)
        }

        fun removeServiceStateListener(listener: ServiceStateListener) {
            listeners.remove(listener)
        }

        private fun dispatchState(service: XposedService?) {
            for (listener in listeners) {
                listener.onServiceStateChanged(service)
            }
        }
    }
}
