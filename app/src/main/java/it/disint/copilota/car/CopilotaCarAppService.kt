package it.disint.copilota.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

class CopilotaCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session {
        return object : Session() {
            override fun onCreateScreen(intent: Intent): Screen {
                CopilotaSurfaceRenderer.attach(carContext)
                CopilotaCarUtils.startLiveGps(carContext)
                lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onDestroy(owner: LifecycleOwner) {
                        CopilotaCarUtils.stopSpeaking()
                        CopilotaCarUtils.stopLiveGps()
                        CopilotaSurfaceRenderer.clear()
                    }
                })
                return HomeScreen(carContext)
            }
        }
    }
}
