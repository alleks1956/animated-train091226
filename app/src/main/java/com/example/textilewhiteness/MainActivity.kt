package com.example.textilewhiteness

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var roiBox: View
    private lateinit var etReference: EditText
    private lateinit var tvResult: TextView
    private lateinit var tvDetails: TextView
    private lateinit var btnExportExcel: Button
    private lateinit var switchRawMode: SwitchMaterial

    private lateinit var cameraManager: CameraManager
    private lateinit var cameraCharacteristics: CameraCharacteristics
    private var hasCamera = false
    private var cameraId: String = ""
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewSize = Size(1280, 720)
    private var isOpening = false

    private var jpegImageReader: ImageReader? = null
    private var rawImageReader: ImageReader? = null
    private var isRawSupported = false

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    @Volatile private var isExposureLocked = false
    @Volatile private var isCalibratingNextFrame = false
    @Volatile private var currentSample = 0

    private var calibrationFactorJpg = 1.0
    private var calibrationFactorRaw = 1.0
    @Volatile private var referenceWhiteness = 85.0 // Белизна эталона, %: вводится на экране

    private val measurementsList = mutableListOf<MeasurementRecord>()

    // Если разрешение выдано, камера откроется в onResume (он вызывается после закрытия диалога)
    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
            if (!isGranted) {
                Toast.makeText(this, "Требуется доступ к камере", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        textureView = findViewById(R.id.textureView)
        roiBox = findViewById(R.id.roiBox)
        etReference = findViewById(R.id.etReference)
        tvResult = findViewById(R.id.tvResult)
        tvDetails = findViewById(R.id.tvDetails)
        btnExportExcel = findViewById(R.id.btnExportExcel)
        switchRawMode = findViewById(R.id.switchRawMode)

        val btnMeasure: Button = findViewById(R.id.btnMeasure)
        val btnCalibrate: Button = findViewById(R.id.btnCalibrate)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        setupCameraCharacteristics()

        getPreferences(Context.MODE_PRIVATE).getString(PREF_REFERENCE, null)?.let {
            etReference.setText(it)
        }

        btnCalibrate.setOnClickListener {
            if (!hasCamera) return@setOnClickListener
            val ref = etReference.text.toString().trim().replace(',', '.').toDoubleOrNull()
            if (ref == null || ref <= 0.0 || ref > 200.0) {
                Toast.makeText(this, "Введите белизну эталона из паспорта (например, 85)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            referenceWhiteness = ref
            getPreferences(Context.MODE_PRIVATE).edit().putString(PREF_REFERENCE, ref.toString()).apply()
            etReference.clearFocus()
            lockExposureAndCalibrate()
        }

        btnMeasure.setOnClickListener {
            if (!hasCamera) return@setOnClickListener
            if (!isExposureLocked) {
                Toast.makeText(this, "Сначала выполните калибровку по эталону!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isCalibratingNextFrame = false
            currentSample++
            triggerDualCapture()
        }

        btnExportExcel.setOnClickListener {
            ExcelExporter.exportToExcel(this, measurementsList)
        }
    }

    private fun setupCameraCharacteristics() {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK) {
                cameraId = id
                cameraCharacteristics = chars
                val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                isRawSupported = capabilities?.contains(
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW
                ) == true
                hasCamera = true
                break
            }
        }

        if (!hasCamera) {
            tvResult.text = "Задняя камера не найдена"
            switchRawMode.isEnabled = false
            return
        }
        if (!isRawSupported) {
            switchRawMode.isEnabled = false
            switchRawMode.text = "RAW не поддерживается устройством"
        }
    }

    override fun onResume() {
        super.onResume()
        if (!hasCamera) return
        startBackgroundThread()
        if (textureView.isAvailable) {
            textureView.post { updateRoiBox() }
            checkPermissionAndOpenCamera()
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    updateRoiBox()
                    checkPermissionAndOpenCamera()
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    updateRoiBox()
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    override fun onPause() {
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    /** Зелёная рамка = ровно та центральная область, по которой считается белизна. */
    private fun updateRoiBox() {
        val w = textureView.width
        val h = textureView.height
        if (w == 0 || h == 0) return
        val lp = roiBox.layoutParams
        lp.width = (w * ROI_FRACTION).toInt()
        lp.height = (h * ROI_FRACTION).toInt()
        roiBox.layoutParams = lp
    }

    private fun checkPermissionAndOpenCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            openCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (isOpening || cameraDevice != null || backgroundHandler == null) return
        val map = cameraCharacteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        isOpening = true

        val jpegSize = map.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
            ?: Size(1920, 1080)
        previewSize = choosePreviewSize(map, jpegSize)

        jpegImageReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    handleJpeg(bytes)
                } catch (e: Exception) {
                    showStatus("Ошибка JPG: ${e.message}", "")
                } finally {
                    image.close()
                }
            }, backgroundHandler)
        }

        if (isRawSupported) {
            val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
            if (rawSize != null) {
                rawImageReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
                    setOnImageAvailableListener({ reader ->
                        val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        try {
                            if (isCalibratingNextFrame) {
                                val base = WhitenessCalculator.calculateFromRawImage(
                                    image, cameraCharacteristics, ROI_FRACTION, 1.0
                                )
                                onCalibrationResult("RAW", CieMath.calibrationFactor(referenceWhiteness, base))
                            } else {
                                val res = WhitenessCalculator.calculateFromRawImage(
                                    image, cameraCharacteristics, ROI_FRACTION, calibrationFactorRaw
                                )
                                saveMeasurement(res)
                            }
                        } catch (e: Exception) {
                            showStatus("Ошибка RAW: ${e.message}", "")
                        } finally {
                            image.close()
                        }
                    }, backgroundHandler)
                }
            }
        }

        cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                isOpening = false
                cameraDevice = camera
                createCameraPreviewSession()
            }
            override fun onDisconnected(camera: CameraDevice) {
                isOpening = false
                camera.close()
                cameraDevice = null
            }
            override fun onError(camera: CameraDevice, error: Int) {
                isOpening = false
                camera.close()
                cameraDevice = null
                showStatus("Ошибка камеры (код $error)", "")
            }
        }, backgroundHandler)
    }

    /** Размер превью с тем же соотношением сторон, что у JPEG, чтобы рамка ROI совпадала с измеряемой областью. */
    private fun choosePreviewSize(map: StreamConfigurationMap, target: Size): Size {
        val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1280, 720)
        val ratio = target.width.toDouble() / target.height
        val fits = sizes.filter { it.width <= 1920 && it.height <= 1080 }
        return fits.filter { abs(it.width.toDouble() / it.height - ratio) < 0.02 }
            .maxByOrNull { it.width * it.height }
            ?: fits.maxByOrNull { it.width * it.height }
            ?: sizes.first()
    }

    private fun createCameraPreviewSession() {
        val camera = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(texture)

        val targets = mutableListOf(previewSurface)
        jpegImageReader?.surface?.let { targets.add(it) }
        rawImageReader?.surface?.let { targets.add(it) }

        previewRequestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface)
            set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
            set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        }

        @Suppress("DEPRECATION")
        camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                previewRequestBuilder?.build()?.let {
                    session.setRepeatingRequest(it, null, backgroundHandler)
                }
            }
            override fun onConfigureFailed(session: CameraCaptureSession) {
                showStatus("Не удалось настроить камеру", "")
            }
        }, backgroundHandler)
    }

    private fun lockExposureAndCalibrate() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return

        builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
        session.setRepeatingRequest(builder.build(), null, backgroundHandler)
        isExposureLocked = true
        isCalibratingNextFrame = true
        tvResult.text = "Калибровка…"
        tvDetails.text = "Экспозиция и AWB заблокированы"

        // Небольшая пауза, чтобы блокировка экспозиции успела примениться
        backgroundHandler?.postDelayed({ triggerDualCapture() }, 500)
    }

    private fun triggerDualCapture() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return

        try {
            val captureBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                jpegImageReader?.surface?.let { addTarget(it) }
                rawImageReader?.surface?.let { addTarget(it) }
                set(CaptureRequest.CONTROL_AE_LOCK, true)
                set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
                set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            }
            session.capture(captureBuilder.build(), null, backgroundHandler)
        } catch (e: Exception) {
            showStatus("Ошибка съёмки: ${e.message}", "")
        }
    }

    /** Декодируем только центральную область JPEG (вместо полного 12–50 Мп кадра в памяти). */
    private fun handleJpeg(bytes: ByteArray) {
        @Suppress("DEPRECATION")
        val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false) ?: return
        val bitmap: Bitmap? = try {
            val w = (decoder.width * ROI_FRACTION).toInt().coerceAtLeast(1)
            val h = (decoder.height * ROI_FRACTION).toInt().coerceAtLeast(1)
            val left = (decoder.width - w) / 2
            val top = (decoder.height - h) / 2
            decoder.decodeRegion(Rect(left, top, left + w, top + h), null)
        } finally {
            decoder.recycle()
        }
        if (bitmap == null) return

        try {
            if (isCalibratingNextFrame) {
                val base = WhitenessCalculator.calculateFromBitmap(bitmap, 1.0f, 1.0)
                onCalibrationResult("JPG", CieMath.calibrationFactor(referenceWhiteness, base))
            } else {
                saveMeasurement(WhitenessCalculator.calculateFromBitmap(bitmap, 1.0f, calibrationFactorJpg))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun onCalibrationResult(format: String, factor: Double?) {
        if (factor != null) {
            if (format == "RAW") calibrationFactorRaw = factor else calibrationFactorJpg = factor
        }
        runOnUiThread {
            val shown = (format == "RAW") == switchRawMode.isChecked
            if (shown || factor == null) {
                if (factor == null) {
                    tvResult.text = "[$format] Калибровка не удалась: кадр слишком тёмный"
                    tvDetails.text = "Проверьте эталон и подсветку, затем повторите"
                } else {
                    tvResult.text = String.format(Locale.US, "[%s] Калибровка выполнена (%.1f%%)", format, referenceWhiteness)
                    tvDetails.text = String.format(Locale.US, "Коэффициент Y: %.4f | экспозиция и AWB заблокированы", factor)
                }
            }
        }
    }

    @Synchronized
    private fun saveMeasurement(result: WhitenessResult) {
        val recordNumber = measurementsList.size + 1
        val currentTime = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date())

        val record = MeasurementRecord(
            id = recordNumber,
            timestamp = currentTime,
            // JPG и RAW одного нажатия «Замер» относятся к одному образцу
            sampleName = "Образец №$currentSample",
            format = result.format,
            cieWhiteness = round(result.cieWhiteness, 2),
            yLuminance = round(result.yLuminance, 2),
            xCoord = round(result.xCoord, 4),
            yCoord = round(result.yCoord, 4)
        )
        measurementsList.add(record)
        val total = measurementsList.size

        runOnUiThread {
            btnExportExcel.text = "Excel ($total)"
            if ((result.format == "RAW") == switchRawMode.isChecked) {
                tvResult.text = String.format(
                    Locale.US, "[%s] Белизна: %.1f%%", result.format, result.cieWhiteness
                )
                tvDetails.text = String.format(
                    Locale.US, "Y: %.1f%% | x: %.3f, y: %.3f | Записей: %d",
                    result.yLuminance, result.xCoord, result.yCoord, total
                )
            }
        }
    }

    private fun round(value: Double, digits: Int): Double =
        String.format(Locale.US, "%.${digits}f", value).toDouble()

    private fun showStatus(title: String, details: String) {
        runOnUiThread {
            tvResult.text = title
            tvDetails.text = details
        }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
        } catch (e: InterruptedException) {
        }
        backgroundThread = null
        backgroundHandler = null
    }

    private fun closeCamera() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        isOpening = false
        jpegImageReader?.close()
        jpegImageReader = null
        rawImageReader?.close()
        rawImageReader = null
    }

    companion object {
        /** Доля кадра по ширине и высоте, по которой считается белизна (центр кадра). */
        private const val ROI_FRACTION = 0.2f
        private const val PREF_REFERENCE = "reference_whiteness"
    }
}
