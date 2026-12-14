package mg.nolag.sensors

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Service au premier plan qui lit les capteurs choisis en continu, a la cadence demandee.
 * Pilote entierement par le module KernelSU via les extras de l'intent :
 *   sensors  : liste separee par des virgules (gyro, accel, mag, baro, light, prox, rotation,
 *              game_rotation, gravity, linear, step, orient, all, ou un nom de capteur)
 *   rate_us  : periode d'echantillonnage en microsecondes (0 = le plus rapide possible)
 *   host/port: (optionnel) envoi UDP de chaque mesure vers cette adresse
 * Etat ecrit toutes les 5 s dans files/status.txt, liste des capteurs dans files/sensors.txt.
 */
class SensorService : Service(), SensorEventListener {

    private lateinit var sm: SensorManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var wl: PowerManager.WakeLock? = null
    private var sock: DatagramSocket? = null
    private var dest: InetSocketAddress? = null

    private val counts = HashMap<String, IntArray>()
    private val triggerSensors = ArrayList<Sensor>()
    private var lastFlush = 0L
    private var registered = 0
    private var rateUs = 5000
    private var spec = "gyro"

    private val trigger = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent) {
            count(event.sensor.name)
            try {
                sm.requestTriggerSensor(this, event.sensor)
            } catch (t: Throwable) {
                Log.w(TAG, "re-trigger: $t")
            }
        }
    }

    private val flusher = object : Runnable {
        override fun run() {
            flush()
            handler?.postDelayed(this, 5000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val t = HandlerThread("nolag-sensors", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
        t.start()
        thread = t
        handler = Handler(t.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        if (intent != null && intent.hasExtra("sensors")) {
            spec = intent.getStringExtra("sensors") ?: "gyro"
            rateUs = intent.getIntExtra("rate_us", 5000)
            prefs.edit()
                .putString("sensors", spec)
                .putInt("rate_us", rateUs)
                .putString("host", intent.getStringExtra("host") ?: "")
                .putInt("port", intent.getIntExtra("port", 0))
                .apply()
        } else {
            // redemarrage automatique par Android : on reprend la derniere configuration
            spec = prefs.getString("sensors", "gyro") ?: "gyro"
            rateUs = prefs.getInt("rate_us", 5000)
        }
        setupSocket(prefs.getString("host", "") ?: "", prefs.getInt("port", 0))
        acquireWakeLock()
        startSensors()
        lastFlush = SystemClock.elapsedRealtime()
        handler?.removeCallbacks(flusher)
        handler?.postDelayed(flusher, 5000L)
        return START_STICKY
    }

    override fun onDestroy() {
        handler?.removeCallbacks(flusher)
        stopSensors()
        try {
            File(filesDir, "status.txt").writeText("running=0\n")
        } catch (t: Throwable) {
            Log.w(TAG, "status: $t")
        }
        sock?.close()
        sock = null
        if (wl?.isHeld == true) wl?.release()
        thread?.quitSafely()
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH, "NoLag Sensors", NotificationManager.IMPORTANCE_MIN)
        )
        val n = Notification.Builder(this, CH)
            .setContentTitle("NoLag Sensors")
            .setContentText("Capteurs actifs")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
        startForeground(1, n)
    }

    private fun acquireWakeLock() {
        if (wl?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val l = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nolag:sensors")
        l.setReferenceCounted(false)
        l.acquire()
        wl = l
    }

    private fun setupSocket(host: String, port: Int) {
        sock?.close()
        sock = null
        dest = null
        if (host.isEmpty() || port <= 0) return
        handler?.post {
            try {
                dest = InetSocketAddress(host, port)
                sock = DatagramSocket()
            } catch (t: Throwable) {
                Log.w(TAG, "udp: $t")
            }
        }
    }

    private fun startSensors() {
        stopSensors()
        val all = sm.getSensorList(Sensor.TYPE_ALL)
        writeSensorList(all)
        val picked = pick(spec, all)
        var ok = 0
        for (s in picked) {
            try {
                val good: Boolean
                if (s.reportingMode == Sensor.REPORTING_MODE_ONE_SHOT) {
                    good = sm.requestTriggerSensor(trigger, s)
                    if (good) triggerSensors.add(s)
                } else {
                    val period = if (s.minDelay > 0) maxOf(rateUs, s.minDelay) else rateUs
                    good = sm.registerListener(this, s, period, 0, handler)
                }
                if (good) {
                    ok++
                    synchronized(counts) { counts[s.name] = intArrayOf(0) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "${s.name}: $t")
            }
        }
        registered = ok
        Log.i(TAG, "registered $ok/${picked.size} sensors, rate=$rateUs us")
    }

    private fun stopSensors() {
        try {
            sm.unregisterListener(this)
        } catch (t: Throwable) {
            Log.w(TAG, "unregister: $t")
        }
        for (s in triggerSensors) {
            try {
                sm.cancelTriggerSensor(trigger, s)
            } catch (t: Throwable) {
                Log.w(TAG, "cancel: $t")
            }
        }
        triggerSensors.clear()
        synchronized(counts) { counts.clear() }
    }

    private fun pick(spec: String, all: List<Sensor>): List<Sensor> {
        val out = LinkedHashSet<Sensor>()
        for (raw in spec.split(",")) {
            val name = raw.trim()
            val tok = name.lowercase()
            if (tok.isEmpty()) continue
            if (tok == "all") {
                out.addAll(all)
                continue
            }
            val type = KEYS[tok]
            if (type != null) {
                val s = sm.getDefaultSensor(type)
                if (s != null) out.add(s)
                continue
            }
            val exact = all.filter { it.name.equals(name, ignoreCase = true) }
            if (exact.isNotEmpty()) {
                out.addAll(exact)
            } else {
                out.addAll(all.filter { it.name.lowercase().contains(tok) })
            }
        }
        return out.toList()
    }

    private fun writeSensorList(all: List<Sensor>) {
        try {
            val sb = StringBuilder()
            for (s in all) {
                sb.append(s.type).append('|').append(s.name).append('|').append(s.vendor)
                    .append('|').append(s.minDelay).append('|').append(s.reportingMode).append('\n')
            }
            File(filesDir, "sensors.txt").writeText(sb.toString())
        } catch (t: Throwable) {
            Log.w(TAG, "sensors.txt: $t")
        }
    }

    private fun count(name: String) {
        synchronized(counts) {
            val c = counts[name]
            if (c == null) counts[name] = intArrayOf(1) else c[0]++
        }
    }

    private fun flush() {
        val now = SystemClock.elapsedRealtime()
        val dt = maxOf(1L, now - lastFlush) / 1000.0
        lastFlush = now
        val sb = StringBuilder()
        sb.append("running=1\n")
        sb.append("sensors=").append(registered).append('\n')
        sb.append("rate_us=").append(rateUs).append('\n')
        sb.append("spec=").append(spec).append('\n')
        synchronized(counts) {
            for ((k, v) in counts) {
                sb.append(k).append('=').append((v[0] / dt).toInt()).append(" Hz\n")
                v[0] = 0
            }
        }
        try {
            File(filesDir, "status.txt").writeText(sb.toString())
        } catch (t: Throwable) {
            Log.w(TAG, "status: $t")
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        count(e.sensor.name)
        val s = sock
        val d = dest
        if (s != null && d != null) {
            val sb = StringBuilder(64)
            sb.append(e.sensor.name).append(',').append(e.timestamp)
            for (v in e.values) sb.append(',').append(v)
            sb.append('\n')
            try {
                val b = sb.toString().toByteArray()
                s.send(DatagramPacket(b, b.size, d))
            } catch (t: Throwable) {
                // reseau indisponible : on ignore, la mesure suivante reessaiera
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    companion object {
        private const val TAG = "NoLagSensors"
        private const val CH = "nolag_sensors"

        @Suppress("DEPRECATION")
        private val KEYS = mapOf(
            "gyro" to Sensor.TYPE_GYROSCOPE,
            "gyro_raw" to Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
            "accel" to Sensor.TYPE_ACCELEROMETER,
            "mag" to Sensor.TYPE_MAGNETIC_FIELD,
            "baro" to Sensor.TYPE_PRESSURE,
            "light" to Sensor.TYPE_LIGHT,
            "prox" to Sensor.TYPE_PROXIMITY,
            "rotation" to Sensor.TYPE_ROTATION_VECTOR,
            "game_rotation" to Sensor.TYPE_GAME_ROTATION_VECTOR,
            "gravity" to Sensor.TYPE_GRAVITY,
            "linear" to Sensor.TYPE_LINEAR_ACCELERATION,
            "step" to Sensor.TYPE_STEP_COUNTER,
            "orient" to Sensor.TYPE_ORIENTATION
        )
    }
}
