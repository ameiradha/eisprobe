package my.eisprobe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.*
import android.text.InputType
import android.util.Size
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.hypot

class Res(val mode: Int, val ok: Boolean, val ratio: Double = 0.0, val gyro: Double = 0.0,
          val frames: Int = 0, val contrast: Double = 0.0, val err: String? = null)

class MainActivity : Activity(), SensorEventListener {
    private lateinit var cm: CameraManager
    private lateinit var sm: SensorManager
    private lateinit var tv: TextureView
    private lateinit var etCam: EditText
    private lateinit var etIds: EditText
    private lateinit var etDur: EditText
    private lateinit var cbRec: CheckBox
    private lateinit var cbStab: CheckBox
    private lateinit var btn: Button
    private lateinit var out: TextView
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private val executor = Executor { handler.post(it) }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var job: Job? = null
    private var measuring = false
    private var gyroSum = 0.0
    private var lastTs = 0L

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        cm = getSystemService(CAMERA_SERVICE) as CameraManager
        sm = getSystemService(SENSOR_SERVICE) as SensorManager
        thread = HandlerThread("cam").also { it.start() }
        handler = Handler(thread.looper)
        val back = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: "0"
        val pad = (12 * resources.displayMetrics.density).toInt()
        tv = TextureView(this)
        etCam = EditText(this).apply { setText(back); hint = "Camera ID" }
        etIds = EditText(this).apply { setText("32772,32781,32828,61444"); hint = "ID: 32772,32781,32768-32800,0x8004" }
        etDur = EditText(this).apply { setText("5"); inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; hint = "Saat setiap ID" }
        cbRec = CheckBox(this).apply { text = "Sertakan stream video (MediaRecorder 1080p)"; isChecked = true }
        cbStab = CheckBox(this).apply { text = "Hidupkan CONTROL_VIDEO_STABILIZATION" }
        btn = Button(this).apply { text = "Mula" }
        out = TextView(this).apply { textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, pad / 2)
            listOf<View>(TextView(this@MainActivity).apply { text = "Camera ID / Senarai ID / Saat per ID" }, etCam, etIds, etDur, cbRec, cbStab, btn, out).forEach { addView(it) }
        }
        val lp = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(tv, lp()); addView(ScrollView(this@MainActivity).apply { addView(right) }, lp())
        })
        btn.setOnClickListener {
            if (job?.isActive == true) { job?.cancel(); return@setOnClickListener }
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 1); return@setOnClickListener
            }
            job = scope.launch {
                btn.text = "Henti"
                try { runTests() }
                catch (e: CancellationException) { log("Dihentikan.") }
                catch (e: Exception) { log("RALAT: ${e.message}") }
                finally { btn.text = "Mula" }
            }
        }
    }

    override fun onResume() { super.onResume(); sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, 5000) } }
    override fun onPause() { super.onPause(); sm.unregisterListener(this); job?.cancel() }
    override fun onDestroy() { super.onDestroy(); scope.cancel(); thread.quitSafely() }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    override fun onSensorChanged(e: SensorEvent) {
        if (measuring && lastTs != 0L) {
            val dt = (e.timestamp - lastTs) * 1e-9
            if (dt in 0.0..0.1) gyroSum += hypot(e.values[0].toDouble(), e.values[1].toDouble()) * dt
        }
        lastTs = e.timestamp
    }

    private fun log(s: String) { out.append(s + "\n") }
    private fun num(s: String): Int? = if (s.startsWith("0x", true)) s.substring(2).toIntOrNull(16) else s.toIntOrNull()
    private fun parseIds(s: String): List<Int> {
        val o = LinkedHashSet<Int>()
        for (t in s.split(Regex("[,;\\s]+")).filter { it.isNotBlank() }) {
            val p = t.split("-").map { num(it) }
            if (p.size == 2 && p[0] != null && p[1] != null) { for (x in p[0]!!..p[1]!!) { o.add(x); if (o.size > 400) break } }
            else if (p.size == 1 && p[0] != null) o.add(p[0]!!)
        }
        return o.toList()
    }
    private fun pickSize(a: Array<Size>?, tw: Int, th: Int): Size {
        val l = a?.toList().orEmpty(); require(l.isNotEmpty()) { "Tiada saiz output" }
        val r = tw.toDouble() / th
        val ok = l.filter { abs(it.width.toDouble() / it.height - r) < 0.02 }.ifEmpty { l }
        return ok.minByOrNull { abs(it.width * it.height - tw * th) }!!
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCamera(id: String): CameraDevice = suspendCancellableCoroutine { c ->
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { if (c.isActive) c.resume(d) else d.close() }
            override fun onDisconnected(d: CameraDevice) { d.close(); if (c.isActive) c.resumeWithException(IOException("kamera terputus")) }
            override fun onError(d: CameraDevice, e: Int) { d.close(); if (c.isActive) c.resumeWithException(IOException("ralat kamera $e")) }
        }, handler)
    }

    private suspend fun createSession(d: CameraDevice, mode: Int, s: List<Surface>): CameraCaptureSession = suspendCancellableCoroutine { c ->
        val cfg = SessionConfiguration(mode, s.map { OutputConfiguration(it) }, executor, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(x: CameraCaptureSession) { if (c.isActive) c.resume(x) else x.close() }
            override fun onConfigureFailed(x: CameraCaptureSession) { if (c.isActive) c.resumeWithException(IllegalStateException("configure gagal")) }
        })
        try { d.createCaptureSession(cfg) } catch (e: Exception) { if (c.isActive) c.resumeWithException(e) }
    }

    private suspend fun runTests() {
        out.text = ""
        val camId = etCam.text.toString().trim()
        val ids = parseIds(etIds.text.toString()).filter { it != 0 }
        if (ids.isEmpty()) { log("Senarai ID kosong"); return }
        if (sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) == null) { log("Tiada gyroscope"); return }
        val durMs = ((etDur.text.toString().toDoubleOrNull() ?: 5.0) * 1000).toLong().coerceIn(2000, 20000)
        val chars = cm.getCameraCharacteristics(camId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val ys = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888), 640, 360)
        val ps = pickSize(map.getOutputSizes(SurfaceTexture::class.java), 1280, 720)
        val fmm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val sw = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f
        val fpx = if (fmm > 0 && sw > 0) fmm / sw * ys.width else ys.width * 0.8f
        val st = tv.surfaceTexture ?: run { log("Preview belum sedia"); return }
        st.setDefaultBufferSize(ps.width, ps.height)
        val prev = Surface(st)
        val an = MotionAnalyzer(ys.width, ys.height)
        val reader = ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, 3)
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.use { im -> val p = im.planes[0]; an.onFrame(p.buffer, p.rowStride) } }, handler)
        log("Kamera $camId, analisis ${ys.width}x${ys.height}, fokus ~%.0fpx\nPegang telefon, halakan ke pemandangan jauh yang ada tekstur, dan GOYANG PERLAHAN kiri-kanan sepanjang ujian.\n".format(fpx))
        val dev = openCamera(camId)
        val results = ArrayList<Res>()
        try {
            val seq = listOf(0) + ids + listOf(0)
            for ((i, m) in seq.withIndex()) {
                log("[${i + 1}/${seq.size}] ID ${if (m == 0) "0 (asas)" else m.toString()}")
                val r = probe(dev, chars, m, reader, prev, an, cbRec.isChecked, cbStab.isChecked, durMs, fpx)
                results.add(r)
                log(if (r.ok) "   ratio=%.3f gyro=%.2frad/s frame=%d".format(r.ratio, r.gyro, r.frames) else "   GAGAL: ${r.err}")
            }
        } finally { dev.close(); reader.close(); prev.release() }
        summarize(results)
    }

    private suspend fun probe(dev: CameraDevice, chars: CameraCharacteristics, mode: Int, reader: ImageReader, prev: Surface,
                              an: MotionAnalyzer, rec: Boolean, stab: Boolean, durMs: Long, fpx: Float): Res {
        var rc: MediaRecorder? = null
        var file: File? = null
        var session: CameraCaptureSession? = null
        try {
            val surfaces = mutableListOf(prev, reader.surface)
            if (rec) {
                file = File(cacheDir, "probe.mp4")
                @Suppress("DEPRECATION")
                rc = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
                rc.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                rc.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rc.setOutputFile(file.absolutePath)
                rc.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                rc.setVideoSize(1920, 1080); rc.setVideoFrameRate(30); rc.setVideoEncodingBitRate(10_000_000)
                rc.prepare()
                surfaces.add(rc.surface)
            }
            session = createSession(dev, mode, surfaces)
            val rb = dev.createCaptureRequest(if (rec) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            surfaces.forEach { rb.addTarget(it) }
            rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            rb.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (stab) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            if (chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true)
                rb.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            session.setRepeatingRequest(rb.build(), null, handler)
            try { rc?.start() } catch (_: Exception) {}
            delay(1200)
            an.start(); gyroSum = 0.0; measuring = true
            val t0 = SystemClock.elapsedRealtime()
            delay(durMs)
            measuring = false; an.stop()
            val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
            if (an.frames < 10) return Res(mode, false, err = "frame tak cukup (${an.frames})")
            val ratio = (an.sumShiftPx / fpx) / maxOf(gyroSum, 1e-6)
            return Res(mode, true, ratio, gyroSum / secs, an.frames, an.contrast)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { return Res(mode, false, err = e.message ?: e.javaClass.simpleName) }
        finally {
            measuring = false
            try { session?.close() } catch (_: Exception) {}
            try { rc?.stop() } catch (_: Exception) {}
            try { rc?.release() } catch (_: Exception) {}
            file?.delete()
            withContext(NonCancellable) { delay(500) }
        }
    }

    private fun warn(r: Res) = (if (r.gyro < 0.08) " ⚠gerak kurang" else "") + (if (r.contrast < 15) " ⚠scene kosong" else "")

    private fun summarize(rs: List<Res>) {
        val base = rs.filter { it.mode == 0 && it.ok }
        if (base.isEmpty()) { log("\nID 0 gagal, tak boleh banding. Cuba nyahtanda 'stream video'."); return }
        val b = base.map { it.ratio }.average()
        log("\n=== KEPUTUSAN (asas=%.3f) ===".format(b))
        if (base.size == 2 && abs(base[0].ratio - base[1].ratio) / b > 0.35) log("⚠ dua bacaan asas tak konsisten, ulang dengan gerakan lebih sekata")
        var best: Res? = null; var bestRel = 9.0
        for (r in rs.filter { it.mode != 0 }) {
            if (!r.ok) { log("${r.mode}: gagal (${r.err})"); continue }
            val rel = r.ratio / b
            log("%d (0x%X): %.2fx → %s%s".format(r.mode, r.mode, rel, if (rel < 0.6) "STABIL" else if (rel < 0.85) "mungkin" else "tidak", warn(r)))
            if (rel < bestRel) { bestRel = rel; best = r }
        }
        if (best != null && bestRel < 0.6) log("\n✅ ID paling stabil: ${best.mode} (0x%X)".format(best.mode))
        else log("\nTiada ID jelas stabil. Cuba julat lebih luas, hidupkan CONTROL_VIDEO_STABILIZATION, atau tukar kamera.")
    }
}
