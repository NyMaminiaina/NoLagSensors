package mg.nolag.sensors

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Activite invisible : sert de plan B pour demarrer le service (et de point d'entree "launcher"). */
class StartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = Intent(this, SensorService::class.java)
        intent.extras?.let { i.putExtras(it) }
        startForegroundService(i)
        finish()
    }
}
