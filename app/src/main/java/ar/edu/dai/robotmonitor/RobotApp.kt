package ar.edu.dai.robotmonitor

import android.app.Application
import ar.edu.dai.robotmonitor.data.RobotRepository
import ar.edu.dai.robotmonitor.local.RobotDatabase
import ar.edu.dai.robotmonitor.mock.MockSettings
import ar.edu.dai.robotmonitor.remote.ApiClient

// Armo las dependencias acá para tener una sola instancia por proceso.
class RobotApp : Application() {
    val repository: RobotRepository by lazy {
        RobotRepository(ApiClient(MockSettings(this)), RobotDatabase.get(this).robotDao())
    }
}
