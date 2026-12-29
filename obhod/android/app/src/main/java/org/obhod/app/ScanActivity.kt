package org.obhod.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** QR с ключом: камерой или из картинки (скриншот из Telegram или панели провайдера). Кадры никуда не сохраняются. */
class ScanActivity : Activity() {
    private lateinit var preview: TextureView
    private lateinit var hint: TextView
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var reader: ImageReader? = null
    private var opening = false
    @Volatile private var done = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = TextureView(this)
        root.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(View(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setStroke(dp(3), Color.WHITE) }
        }, FrameLayout.LayoutParams(dp(250), dp(250), Gravity.CENTER))

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        hint = TextView(this).apply {
            text = I18n.t("scan_hint"); textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
        }
        bottom.addView(hint, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) })
        val row = LinearLayout(this)
        fun button(label: String, bg: Int, action: () -> Unit) = TextView(this).apply {
            text = label; textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setPadding(dp(20), 0, dp(20), 0)
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(22).toFloat() }
            setOnClickListener { action() }
        }
        row.addView(button(I18n.t("scan_image"), MainActivity.ACCENT) { pickImage() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
        row.addView(button(I18n.t("cancel"), MainActivity.CARD) { finish() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)).apply { marginStart = dp(10) })
        bottom.addView(row, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        root.addView(bottom, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins(dp(24), 0, dp(24), dp(72))
        })
        setContentView(root)

        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = openCamera()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        if (!allowed()) requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    private fun allowed() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (allowed()) openCamera() else hint.text = I18n.t("scan_no_camera")
    }

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("qr").also { it.start(); handler = Handler(it.looper) }
        openCamera()
    }

    override fun onPause() {
        closeCamera()
        thread?.quitSafely()
        thread = null
        handler = null
        super.onPause()
    }

    private fun closeCamera() {
        opening = false
        runCatching { camera?.close() }
        runCatching { reader?.close() }
        camera = null
        reader = null
    }

    private fun openCamera() {
        val h = handler ?: return
        if (opening || camera != null || !preview.isAvailable || !allowed()) return
        val manager = getSystemService(CameraManager::class.java)
        try {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: throw IllegalStateException("no camera")
            val sizes = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                .getOutputSizes(ImageFormat.YUV_420_888)
            val size = sizes.minByOrNull { Math.abs(it.width * it.height - 1280 * 720) }!!
            opening = true
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    if (!opening) { c.close(); return }
                    camera = c
                    runCatching { startPreview(c, size, h) }.onFailure { failed(it) }
                }
                override fun onDisconnected(c: CameraDevice) = c.close()
                override fun onError(c: CameraDevice, error: Int) { c.close(); failed(null) }
            }, Handler(mainLooper))
        } catch (e: SecurityException) {
            failed(e)
        } catch (e: Exception) {
            failed(e)
        }
    }

    private fun failed(e: Throwable?) {
        opening = false
        Log.write("ошибка", "камера: ${e?.message ?: "не открылась"}")
        hint.text = I18n.t("scan_no_camera")
    }

    @Suppress("DEPRECATION") // createCaptureSession(List) работает на всех версиях с Android 10
    private fun startPreview(c: CameraDevice, size: Size, h: Handler) {
        val texture = preview.surfaceTexture ?: return
        texture.setDefaultBufferSize(size.width, size.height)
        fitPreview(size)
        val screen = Surface(texture)
        val frames = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { reader = it }
        frames.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            val source = img.use {
                val plane = it.planes[0]
                val data = ByteArray(plane.buffer.remaining()).also { b -> plane.buffer.get(b) }
                // Последняя строка плоскости бывает короче шага, поэтому дополняем массив
                val full = if (data.size < plane.rowStride * it.height) data.copyOf(plane.rowStride * it.height) else data
                PlanarYUVLuminanceSource(full, plane.rowStride, it.height, 0, 0, it.width, it.height, false)
            }
            if (!done) decode(source)?.let { text -> runOnUiThread { finishWith(text) } }
        }, h)
        c.createCaptureSession(listOf(screen, frames.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (camera !== c) return
                runCatching {
                    s.setRepeatingRequest(c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(screen)
                        addTarget(frames.surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }.build(), null, h)
                }.onFailure { failed(it) }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) = failed(null)
        }, Handler(mainLooper))
    }

    /** Кадр камеры заполняет экран без искажений, лишнее обрезается. */
    private fun fitPreview(size: Size) {
        val w = preview.width.toFloat()
        val h = preview.height.toFloat()
        val fw = size.height.toFloat() // экран вертикальный, а матрица камеры лежит на боку
        val fh = size.width.toFloat()
        val k = maxOf(w / fw, h / fh)
        preview.setTransform(Matrix().apply { setScale(k * fw / w, k * fh / h, w / 2, h / 2) })
    }

    private fun pickImage() {
        @Suppress("DEPRECATION")
        runCatching { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 2) }
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        Thread {
            val text = runCatching {
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val big = maxOf(info.size.width, info.size.height)
                    if (big > 2000) d.setTargetSize(maxOf(1, info.size.width * 2000 / big), maxOf(1, info.size.height * 2000 / big))
                }
                val px = IntArray(bmp.width * bmp.height)
                bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                decode(RGBLuminanceSource(bmp.width, bmp.height, px))
            }.getOrNull()
            runOnUiThread { if (text != null) finishWith(text) else hint.text = I18n.t("scan_not_found") }
        }.start()
    }

    private fun finishWith(text: String) {
        if (done) return
        done = true
        setResult(RESULT_OK, Intent().putExtra(TEXT, text))
        finish()
    }

    companion object {
        const val TEXT = "text"
        private val HINTS = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8")

        /** Текст QR или null. Светлый код на тёмном фоне (тёмная тема) — вторая попытка с инверсией. */
        fun decode(source: LuminanceSource): String? {
            for (s in listOf(source, source.invert())) {
                for (b in listOf(HybridBinarizer(s), GlobalHistogramBinarizer(s))) {
                    runCatching { return QRCodeReader().decode(BinaryBitmap(b), HINTS).text }
                }
            }
            return null
        }
    }
}
