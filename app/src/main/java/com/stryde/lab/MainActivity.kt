package com.stryde.lab

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.hardware.*
import android.os.*
import android.widget.*
import com.google.android.gms.location.*
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

object Store {
    fun p(c: Context): SharedPreferences = c.getSharedPreferences("stryde", Context.MODE_PRIVATE)
    fun add(c: Context, type: Int, conf: Int) {
        val l = (p(c).getString("act", "") ?: "").split("\n").filter { it.isNotBlank() }.toMutableList()
        l.add("${System.currentTimeMillis()},$type,$conf")
        while (l.size > 600) l.removeAt(0)
        p(c).edit().putString("act", l.joinToString("\n")).apply()
    }
    fun acts(c: Context): List<Triple<Long, Int, Int>> =
        (p(c).getString("act", "") ?: "").split("\n").mapNotNull {
            val s = it.split(","); if (s.size == 3) Triple(s[0].toLong(), s[1].toInt(), s[2].toInt()) else null }
}

class ActivityReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (ActivityRecognitionResult.hasResult(i)) {
            val a = ActivityRecognitionResult.extractResult(i)!!.mostProbableActivity
            Store.add(c, a.type, a.confidence)
        }
    }
}

class Detector {
    var verified = 0; var pending = 0; var rejected = 0; var raw = 0
    var state = "Still"
    private var base = Double.NaN; private var sm = 0.0
    private var p1v = 0.0; private var p1t = 0L; private var p2v = 0.0; private var n = 0
    private val seq = ArrayList<Pair<Long, Double>>()
    private var locked = false

    fun feed(t: Long, m: Double) {
        if (base.isNaN()) base = m
        base += 0.02 * (m - base)
        sm += 0.35 * ((m - base) - sm)
        if (n >= 2 && p1v > p2v && p1v >= sm && p1v > 1.2) peak(p1t, p1v)
        p2v = p1v; p1v = sm; p1t = t; n++
    }
    private fun peak(t: Long, a: Double) {
        val last = seq.lastOrNull()
        if (last != null && t - last.first < 280) return
        raw++
        if (a > 18) { rejected += 1 + pending; pending = 0; seq.clear(); locked = false; state = "Too violent"; return }
        if (last != null && t - last.first > 2000) flush()
        seq.add(Pair(t, a)); if (seq.size > 8) seq.removeAt(0)
        if (seq.size < 5) { pending++; state = "Checking"; return }
        val w = seq.takeLast(5)
        val ints = (1 until w.size).map { (w[it].first - w[it - 1].first).toDouble() }
        val hz = 1000.0 / ints.average()
        if (cv(ints) <= 0.30 && cv(w.map { it.second }) <= 0.50 && hz in 0.8..3.3) {
            if (!locked) { verified += pending + 1; pending = 0; locked = true } else verified++
            state = "Walking"
        } else { rejected += pending + 1; pending = 0; locked = false; state = "Irregular" }
    }
    fun flush() { rejected += pending; pending = 0; seq.clear(); locked = false }
    fun idle(now: Long) { val l = seq.lastOrNull() ?: return; if (now - l.first > 2000) { flush(); state = "Still" } }
    private fun cv(a: List<Double>): Double { val m = a.average(); return if (m == 0.0) 9.0 else sqrt(a.map { (it - m) * (it - m) }.average()) / m }
}

class MainActivity : Activity(), SensorEventListener {
    private val det = Detector()
    private lateinit var sm: SensorManager
    private lateinit var tv: TextView
    private lateinit var lg: TextView
    private val h = Handler(Looper.getMainLooper())
    private var latest = -1f; private var lastC = -1f; private var winStart = 0L; private var lastAV = 0
    private var ready = false
    private var tot = IntArray(4)   // os, verified, flagged, rejected
    private val lines = ArrayList<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val names = mapOf(0 to "In vehicle", 1 to "Bicycle", 2 to "On foot", 3 to "Still", 4 to "Unknown", 5 to "Tilting", 7 to "Walking", 8 to "Running")
    private val tick = object : Runnable {
        override fun run() {
            det.idle(System.currentTimeMillis())
            if (System.currentTimeMillis() - winStart >= 10000) closeWindow()
            render(); h.postDelayed(this, 1000)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        sm = getSystemService(SENSOR_SERVICE) as SensorManager
        val sp = Store.p(this)
        sp.getString("tot", null)?.split(",")?.map { it.toInt() }?.let { if (it.size == 4) tot = it.toIntArray() }
        sp.getString("log", "")?.split("\n")?.filter { it.isNotBlank() }?.let { lines.addAll(it) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 80, 40, 40) }
        tv = TextView(this).apply { textSize = 18f }
        lg = TextView(this).apply { textSize = 11f; typeface = Typeface.MONOSPACE }
        val row = LinearLayout(this)
        row.addView(Button(this).apply { text = "Reset"; setOnClickListener { tot = IntArray(4); lines.clear(); save() } })
        row.addView(Button(this).apply { text = "Copy report"; setOnClickListener {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("stryde", report()))
            Toast.makeText(this@MainActivity, "Report copied", Toast.LENGTH_SHORT).show() } })
        col.addView(TextView(this).apply { text = "Stryde Lab"; textSize = 26f })
        col.addView(tv); col.addView(row); col.addView(lg)
        setContentView(ScrollView(this).apply { addView(col) })
        if (Build.VERSION.SDK_INT >= 29 && checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), 1)
        else startActivityUpdates()
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, g: IntArray) {
        super.onRequestPermissionsResult(rc, p, g); startActivityUpdates()
    }

    private fun startActivityUpdates() {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(this, 0, Intent(this, ActivityReceiver::class.java), flags)
        try { ActivityRecognition.getClient(this).requestActivityUpdates(5000L, pi) } catch (e: SecurityException) {}
    }

    override fun onResume() {
        super.onResume()
        ready = false
        val step = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        if (step == null) tv.text = "This phone has no hardware step counter."
        else sm.registerListener(this, step, SensorManager.SENSOR_DELAY_NORMAL)
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        h.post(tick)
    }

    override fun onPause() {
        super.onPause()
        closeWindow(); h.removeCallbacks(tick); sm.unregisterListener(this)
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER)
            det.feed(System.currentTimeMillis(), sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble()))
        else if (e.sensor.type == Sensor.TYPE_STEP_COUNTER) {
            latest = e.values[0]
            if (!ready) {
                ready = true
                val sp = Store.p(this); val lc = sp.getFloat("lc", -1f); val lt = sp.getLong("lt", 0L); val now = System.currentTimeMillis()
                if (lc >= 0 && lt > 0) { val d = if (latest >= lc) latest - lc else latest; if (d > 0) evaluate(lt, now, d.toInt(), -1, "bg") }
                lastC = latest; winStart = now; lastAV = det.verified; save()
            }
        }
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun closeWindow() {
        if (!ready) return
        val now = System.currentTimeMillis(); val d = (latest - lastC).toInt()
        if (d > 0) evaluate(winStart, now, d, det.verified - lastAV, "fg")
        lastC = latest; winStart = now; lastAV = det.verified; save()
    }

    private fun group(t: Int) = when (t) { 0 -> "vehicle"; 1 -> "bike"; 2, 7, 8 -> "foot"; 3 -> "still"; else -> "other" }

    private fun fractions(s: Long, e: Long): Map<String, Double>? {
        val a = Store.acts(this)
        if (a.isEmpty() || e <= s) return null
        val m = HashMap<String, Long>()
        var cur = a.lastOrNull { it.first <= s }; var cursor = s
        for (x in a.filter { it.first > s && it.first < e }) {
            if (cur != null) m[group(cur.second)] = (m[group(cur.second)] ?: 0L) + (x.first - cursor)
            cursor = x.first; cur = x
        }
        if (cur != null) m[group(cur.second)] = (m[group(cur.second)] ?: 0L) + (e - cursor)
        if (m.values.sum() < 0.3 * (e - s)) return null
        return m.mapValues { it.value.toDouble() / (e - s) }
    }

    private fun evaluate(s: Long, e: Long, os: Int, accel: Int, kind: String) {
        var score = 1.0; var reject = false; val why = ArrayList<String>()
        val f = fractions(s, e)
        if (f == null) { score -= 0.2; why.add("no activity data") }
        else {
            val veh = f["vehicle"] ?: 0.0; val foot = f["foot"] ?: 0.0; val bike = f["bike"] ?: 0.0
            if (veh > 0.5) { reject = true; why.add("vehicle ${(veh * 100).toInt()}%") }
            else if (veh > 0.1) { score -= 0.3; why.add("some vehicle") }
            if (bike > 0.5) { score -= 0.5; why.add("bicycle") }
            if (foot < 0.3) { score -= 0.5; why.add("not walking") }
        }
        if (os / max(1.0, (e - s) / 1000.0) > 4.0) { reject = true; why.add("rate>4/s") }
        if (accel >= 0 && os >= 10 && accel < os * 0.5) { score -= 0.4; why.add("no steady rhythm") }
        val v = if (reject) "REJECT" else if (score >= 0.7) "OK" else if (score >= 0.4) "FLAG" else "REJECT"
        tot[0] += os
        when (v) { "OK" -> tot[1] += os; "FLAG" -> tot[2] += os; else -> tot[3] += os }
        lines.add("${fmt.format(Date(e))} $kind ${os}st $v ${"%.1f".format(score)} accel=$accel ${why.joinToString(",")}")
        while (lines.size > 120) lines.removeAt(0)
    }

    private fun save() {
        Store.p(this).edit().putFloat("lc", latest).putLong("lt", System.currentTimeMillis())
            .putString("tot", tot.joinToString(",")).putString("log", lines.joinToString("\n")).apply()
    }

    private fun render() {
        val a = Store.acts(this).lastOrNull()
        val act = if (a == null) "no data yet" else "${names[a.second] ?: "Unknown"} (${a.third}%, ${(System.currentTimeMillis() - a.first) / 1000}s ago)"
        tv.text = "OS counter steps: ${tot[0]}\nVERIFIED: ${tot[1]}\nFlagged: ${tot[2]}   Rejected: ${tot[3]}\n\n" +
            "Motion: ${det.state}\nAccel verified: ${det.verified}  checking: ${det.pending}  rejected: ${det.rejected}\nActivity: $act"
        lg.text = lines.takeLast(40).reversed().joinToString("\n")
    }

    private fun report() = "Stryde Lab | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE}\n" +
        "OS=${tot[0]} verified=${tot[1]} flagged=${tot[2]} rejected=${tot[3]}\n" + lines.joinToString("\n")
}
