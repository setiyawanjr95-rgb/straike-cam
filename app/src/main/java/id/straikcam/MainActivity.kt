package id.straikcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import id.straikcam.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var feedback: Feedback
    private var support: CameraSupport? = null
    private var heights: List<Int> = listOf(1080)
    private var fpsOptions: List<Int> = listOf(30)

    private val requiredPermissions: Array<String>
        get() = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val cameraOk = result[Manifest.permission.CAMERA] ?: hasPermission(Manifest.permission.CAMERA)
            val micOk = result[Manifest.permission.RECORD_AUDIO] ?: hasPermission(Manifest.permission.RECORD_AUDIO)
            if (cameraOk && micOk) {
                setupQualityPickers()
                startStandby()
            } else {
                Toast.makeText(this, "Izin kamera dan mikrofon wajib untuk Siaga", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        feedback = Feedback(this)

        binding.btnStandby.setOnClickListener {
            when (AppState.status.value.mode) {
                Mode.OFF, Mode.ERROR -> requestAndStart()
                else -> sendToService(StandbyService.ACTION_SHUTDOWN)
            }
        }
        binding.btnBattery.setOnClickListener { openBatterySettings() }
        binding.btnUpdate.setOnClickListener { checkUpdate(auto = false) }
        binding.btnCrashClose.setOnClickListener {
            CrashLog.clear(this)
            showCrash()
        }
        showCrash()
        binding.tvVersion.text = "v" + (packageManager.getPackageInfo(packageName, 0).versionName ?: "")
        binding.btnTestTone.setOnClickListener {
            feedback.recordingStarted()
            Handler(Looper.getMainLooper()).postDelayed({ feedback.recordingStopped() }, 1200)
        }

        binding.chkPreRoll.isChecked = Prefs.preRoll(this)
        binding.chkSound.isChecked = Prefs.sound(this)
        binding.chkVibrate.isChecked = Prefs.vibrate(this)
        binding.chkStabilize.isChecked = LensPrefs.stabilize(this)
        binding.chkStabilize.setOnCheckedChangeListener { _, on -> LensPrefs.setStabilize(this, on) }
        binding.chkPreRoll.setOnCheckedChangeListener { _, on ->
            Prefs.setPreRoll(this, on)
            refreshQualityHint(VideoPrefs.height(this), VideoPrefs.fps(this))
        }
        binding.chkSound.setOnCheckedChangeListener { _, on -> Prefs.setSound(this, on) }
        binding.chkVibrate.setOnCheckedChangeListener { _, on -> Prefs.setVibrate(this, on) }

        setupQualityPickers()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppState.status.collect { render(it) }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val mode = AppState.status.value.mode
        if (mode == Mode.OFF || mode == Mode.ERROR) checkUpdate(auto = true)
    }

    private fun showCrash() {
        val log = CrashLog.read(this)
        binding.crashInfo.visibility = if (log == null) View.GONE else View.VISIBLE
        binding.btnCrashClose.visibility = if (log == null) View.GONE else View.VISIBLE
        if (log != null) binding.crashInfo.text = "Aplikasi sempat crash. Kirim teks ini ke developer:\n\n$log"
    }

    private var updating = false

    /** Looks for a newer release; when found, downloads it and opens the Android installer. */
    private fun checkUpdate(auto: Boolean) {
        if (updating) return
        updating = true
        val info = binding.updateInfo
        if (!auto) { info.visibility = View.VISIBLE; info.text = "Mengecek update..." }
        val ui = Handler(Looper.getMainLooper())
        Thread {
            when (val result = Updater.check(this)) {
                is Updater.Check.Newer -> {
                    val r = result.release
                    ui.post { info.visibility = View.VISIBLE; info.text = "Versi ${r.name} ditemukan, mengunduh..." }
                    try {
                        val apk = Updater.download(this, r) { pct ->
                            ui.post { info.text = "Mengunduh versi ${r.name}: $pct%" }
                        }
                        ui.post {
                            if (!packageManager.canRequestPackageInstalls()) {
                                info.text = "Izinkan Straik Cam memasang aplikasi, lalu tekan Cek update lagi."
                                startActivity(
                                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
                                )
                            } else {
                                info.text = "Versi ${r.name} siap, ikuti layar pemasangan."
                                try { Updater.install(this, apk) } catch (e: Exception) {
                                    info.text = "Gagal memasang update: ${e.message}"
                                }
                            }
                        }
                    } catch (e: Exception) {
                        ui.post { info.visibility = View.VISIBLE; info.text = "Gagal mengunduh update" }
                    }
                }
                is Updater.Check.UpToDate -> if (!auto) ui.post { info.text = "Sudah versi terbaru" }
                is Updater.Check.Failed -> if (!auto) ui.post { info.text = "Cek update gagal: ${result.reason}" }
            }
            ui.post { updating = false }
        }.start()
    }

    /** Fills the size / fps / lens chips with only what this phone can record (like the stock camera). */
    private fun setupQualityPickers() {
        support = try {
            CameraSupport(this, LensPrefs.ultraWide(this))
        } catch (e: Exception) {
            null
        }
        heights = (support?.supportedHeights()?.ifEmpty { null } ?: listOf(720, 1080)).sortedDescending()
        val savedHeight = VideoPrefs.height(this)
        val height = savedHeight.takeIf { it in heights } ?: 1080.takeIf { it in heights } ?: heights.first()
        VideoPrefs.setHeight(this, height)
        fillChips(binding.chipsResolution, heights.map { sizeName(it) }, heights.indexOf(height)) { pos ->
            VideoPrefs.setHeight(this, heights[pos])
            setupQualityPickers()
        }

        // 60 fps hanya ditawarkan kalau kamera benar-benar memberinya ke aplikasi (rentang AE >= 60).
        // Samsung A55 misalnya menyimpannya untuk kamera bawaan; tanpa ini tombol 60 diam-diam jatuh ke 30.
        fpsOptions = listOf(60, 30).filter {
            it == 30 || (support?.supports(height, it) == true && support?.effectiveFps(it) == it)
        }
        val fps = VideoPrefs.fps(this).takeIf { it in fpsOptions } ?: 30
        VideoPrefs.setFps(this, fps)
        fillChips(binding.chipsFps, fpsOptions.map { "$it" }, fpsOptions.indexOf(fps)) { pos ->
            VideoPrefs.setFps(this, fpsOptions[pos])
            setupQualityPickers()
        }

        val wideOk = support?.ultraWideAvailable == true
        val wide = wideOk && LensPrefs.ultraWide(this)
        fillChips(binding.chipsLens, if (wideOk) listOf("0.5×", "1×") else listOf("1×"), if (wide) 0 else if (wideOk) 1 else 0) { pos ->
            LensPrefs.setUltraWide(this, wideOk && pos == 0)
            setupQualityPickers()
        }

        refreshQualityHint(height, fps)
        binding.camInfo.text = support?.report() ?: "Kamera tidak terbaca"
    }

    private fun sizeName(height: Int) = when (height) {
        2160 -> "UHD"
        1080 -> "FHD"
        else -> "HD"
    }

    /** One row of pill buttons; the selected one is highlighted like the stock camera app. */
    private fun fillChips(group: ViewGroup, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        group.removeAllViews()
        val accent = ContextCompat.getColor(this, R.color.accent)
        labels.forEachIndexed { i, label ->
            val on = i == selected
            val chip = TextView(this).apply {
                text = label
                gravity = android.view.Gravity.CENTER
                textSize = 16f
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
                setTextColor(if (on) accent else Color.WHITE)
                background = if (on) ContextCompat.getDrawable(context, R.drawable.bg_chip_on) else null
                isEnabled = group.isEnabled
                setOnClickListener { if (!on) onPick(i) }
            }
            val lp = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            lp.marginEnd = (4 * resources.displayMetrics.density).toInt()
            group.addView(chip, lp)
        }
        // Fewer options than the widest row: keep chips the same width by padding with empty space.
        repeat(3 - labels.size) {
            group.addView(View(this), android.widget.LinearLayout.LayoutParams(0, 1, 1f))
        }
    }

    /** Describes the pick like the stock camera, plus the bitrate taken from the phone's own camera profile. */
    private fun refreshQualityHint(height: Int, fps: Int) {
        val name = when (height) {
            2160 -> "Ultra HD (4K)"
            1080 -> "Full HD"
            else -> "HD"
        }
        val motion = if (fps >= 60) "frame rate halus" else "frame rate standar"
        val s = support
        if (s == null) {
            binding.qualityHint.text = "Resolusi $name dengan $motion."
            return
        }
        val trial = when {
            fps >= 60 && !s.cameraConfirms(height, 60) -> " 60 fps masih uji coba di HP ini."
            s.effectiveFps(60) < 60 -> " 60 fps tidak tersedia: kamera HP ini hanya memberi 30 fps ke aplikasi."
            else -> ""
        }
        val cap = if (Prefs.preRoll(this)) StandbyService.PRE_ROLL_MAX_BITRATE else Int.MAX_VALUE
        val mbps = s.videoBitrate(height, s.effectiveFps(fps), cap) / 1_000_000
        val source = if (s.stockProfile(height) != null) "ikut kamera bawaan" else "profil bawaan tidak terbaca"
        binding.qualityHint.text = "Resolusi $name dengan $motion. $mbps Mbps, $source.$trial"
    }

    private var pulse: android.animation.ObjectAnimator? = null
    private var pulseMode: Mode? = null

    private fun render(status: Status) {
        binding.status.text = status.message
        // label on the round button, pill text, accent color
        val (label, pill, color) = when (status.mode) {
            Mode.OFF -> Triple("SIAGA", "SIAGA MATI", "#FF0E7C6B")
            Mode.ERROR -> Triple("SIAGA", "ERROR", "#FF0E7C6B")
            Mode.LOADING -> Triple("MEMUAT", "MENYIAPKAN", "#FF3A5266")
            Mode.STANDBY -> Triple("MATIKAN\nSIAGA", "SIAGA NYALA", "#FF19C3A5")
            Mode.RECORDING -> Triple("MEREKAM", "REC", "#FFF0443D")
        }
        val accent = Color.parseColor(color)
        binding.btnStandby.text = label
        binding.btnStandby.backgroundTintList = ColorStateList.valueOf(accent)
        binding.ring.backgroundTintList = ColorStateList.valueOf(accent)
        binding.statePill.text = pill
        val pillColor = when (status.mode) {
            Mode.OFF -> Color.parseColor("#FF8BA3B3")
            Mode.ERROR -> Color.parseColor("#FFFF8A80")
            Mode.LOADING -> Color.parseColor("#FFFFB547")
            else -> accent
        }
        binding.statePill.setTextColor(pillColor)
        binding.statePill.backgroundTintList = ColorStateList.valueOf((pillColor and 0x00FFFFFF) or 0x33000000)
        binding.status.setTextColor(Color.parseColor(if (status.mode == Mode.ERROR) "#FFFF8A80" else "#FF8BA3B3"))
        updatePulse(status.mode)

        val editable = status.mode == Mode.OFF || status.mode == Mode.ERROR
        listOf<View>(binding.chipsLens, binding.chipsResolution, binding.chipsFps, binding.chkPreRoll, binding.chkStabilize).forEach {
            it.isEnabled = editable
            if (it is ViewGroup) for (i in 0 until it.childCount) it.getChildAt(i).isEnabled = editable
            it.alpha = if (editable) 1f else 0.4f
        }
        binding.settingsNote.visibility = if (editable) View.GONE else View.VISIBLE
    }

    /** Ring around the main button breathes while standing by, faster while recording. */
    private fun updatePulse(mode: Mode) {
        if (mode == pulseMode) return
        pulseMode = mode
        pulse?.cancel()
        pulse = null
        val ring = binding.ring
        if (mode == Mode.OFF || mode == Mode.ERROR) {
            ring.visibility = View.INVISIBLE
            return
        }
        ring.visibility = View.VISIBLE
        val fast = mode == Mode.RECORDING
        val holder = android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 0.95f, if (fast) 1.18f else 1.1f)
        val holderY = android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.95f, if (fast) 1.18f else 1.1f)
        val fade = android.animation.PropertyValuesHolder.ofFloat(View.ALPHA, 0.9f, 0f)
        pulse = android.animation.ObjectAnimator.ofPropertyValuesHolder(ring, holder, holderY, fade).apply {
            duration = if (fast) 900L else 1800L
            repeatCount = android.animation.ObjectAnimator.INFINITE
            interpolator = android.view.animation.DecelerateInterpolator()
            start()
        }
    }

    override fun onDestroy() {
        pulse?.cancel()
        super.onDestroy()
    }

    private fun requestAndStart() {
        val missing = requiredPermissions.filterNot(::hasPermission)
        if (missing.isEmpty()) startStandby() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startStandby() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, StandbyService::class.java).setAction(StandbyService.ACTION_START),
        )
    }

    private fun sendToService(action: String) {
        startService(Intent(this, StandbyService::class.java).setAction(action))
    }

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun openBatterySettings() {
        val power = getSystemService(PowerManager::class.java)
        val intent = if (!power.isIgnoringBatteryOptimizations(packageName)) {
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }
}
