package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import kotlin.math.abs

/**
 * The pairing scanner's camera: the back camera shows on [start]'s preview Surface
 * (a SurfaceView's, which the camera sizes) and about five frames a second go to
 * [CodeReader]. Frames stay in one reused buffer, wiped on [stop]; no frame, crop or
 * decoded text is saved, logged or copied anywhere else. Use from the main thread;
 * [onScan] and [onFailure] run there too. After a [Scan.Invitation] it stops reading
 * and keeps the preview until [stop]. Failures stop the camera first.
 */
internal class CodeCamera(
    context: Context,
    private val reader: CodeReader = CodeReader(),
    private val onScan: (Scan) -> Unit,
    private val onFailure: (Failure) -> Unit,
) {
    enum class Failure { noCamera, noPermission, error, timedOut }

    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { fail(Failure.timedOut) }
    /** Changes on every start and stop, so late camera callbacks can't touch a newer run. */
    private var generation = 0
    private var torchOn = false
    private var frames: Frames? = null
    private var images: ImageReader? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null

    fun start(preview: Surface) {
        stop()
        open(generation, preview)?.let(::fail)
    }

    private fun open(run: Int, preview: Surface): Failure? = try {
        val cameras = context.getSystemService(CameraManager::class.java)
        val id = cameras?.cameraIdList?.firstOrNull {
            cameras.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK
        }
        when {
            cameras == null || id == null -> Failure.noCamera
            context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ->
                Failure.noPermission
            else -> {
                val traits = cameras.getCameraCharacteristics(id)
                val size = traits.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.YUV_420_888)
                    ?.minByOrNull { abs(it.width - WIDTH) + abs(it.height - HEIGHT) }
                    ?: throw IllegalStateException()
                val autofocus = traits.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                    ?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
                val analysis = Frames(run, size).also { frames = it }
                images = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also {
                    it.setOnImageAvailableListener(analysis, analysis.handler)
                }
                main.postDelayed(timeout, TIMEOUT_MILLIS)
                cameras.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (run != generation) return camera.close()
                        device = camera
                        configure(run, camera, preview, autofocus)
                    }

                    override fun onDisconnected(camera: CameraDevice) = lost(run, camera)
                    override fun onError(camera: CameraDevice, error: Int) = lost(run, camera)
                }, main)
                null
            }
        }
    } catch (_: SecurityException) {
        Failure.noPermission
    } catch (_: Exception) {
        Failure.error
    }

    /** The light, through the repeating request's torch mode. Also applies to later starts. */
    fun torch(on: Boolean) {
        torchOn = on
        if (session != null) repeat()
    }

    /** Closes the session, camera, frames and thread. Safe to call twice or before [start]. */
    fun stop() {
        generation++
        main.removeCallbacks(timeout)
        val session = session
        val device = device
        val images = images
        val frames = frames
        this.session = null
        this.device = null
        this.images = null
        this.frames = null
        request = null
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { images?.close() }
        frames?.close()
    }

    private fun configure(run: Int, camera: CameraDevice, preview: Surface, autofocus: Boolean) {
        val analysis = images?.surface ?: return fail(Failure.error)
        val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(analysis))
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (run != generation) return configured.close()
                session = configured
                request = try {
                    camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(preview)
                        addTarget(analysis)
                        if (autofocus) {
                            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                    }
                } catch (_: Exception) {
                    return fail(Failure.error)
                }
                repeat()
            }

            override fun onConfigureFailed(configured: CameraCaptureSession) {
                configured.close()
                if (run == generation) fail(Failure.error)
            }
        }
        try {
            camera.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, context.mainExecutor, callback),
            )
        } catch (_: Exception) {
            fail(Failure.error)
        }
    }

    private fun repeat() {
        val session = session ?: return
        val request = request ?: return
        try {
            request.set(
                CaptureRequest.FLASH_MODE,
                if (torchOn) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF,
            )
            session.setRepeatingRequest(request.build(), null, main)
        } catch (_: Exception) {
            fail(Failure.error)
        }
    }

    private fun lost(run: Int, camera: CameraDevice) {
        camera.close()
        if (run == generation) fail(Failure.error)
    }

    private fun fail(failure: Failure) {
        stop()
        onFailure(failure)
    }

    /** Runs on the main thread: drops results of a run that has ended. */
    private fun deliver(run: Int, scan: Scan) {
        if (run != generation) {
            if (scan is Scan.Invitation) scan.bytes.fill(0)
            return
        }
        if (scan is Scan.Invitation) main.removeCallbacks(timeout)
        onScan(scan)
    }

    /** One run's analysis: its own thread and one reused luminance buffer. */
    private inner class Frames(private val run: Int, size: Size) : ImageReader.OnImageAvailableListener {
        private val thread = HandlerThread("CodeCamera", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val handler = Handler(thread.looper)
        private var luminance = ByteArray(size.width * size.height)
        private var last = 0L
        @Volatile private var reading = true

        override fun onImageAvailable(source: ImageReader) {
            val image = try {
                source.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return
            val scan = try {
                val now = SystemClock.elapsedRealtime()
                if (!reading || now - last < FRAME_MILLIS) return
                last = now
                val width = image.width
                val height = image.height
                if (luminance.size != width * height) {
                    luminance.fill(0)
                    luminance = ByteArray(width * height)
                }
                val plane = image.planes[0]
                val pixels = plane.buffer
                val stride = plane.rowStride
                val step = plane.pixelStride
                for (row in 0 until height) {
                    if (step == 1) {
                        pixels.position(row * stride)
                        pixels.get(luminance, row * width, width)
                    } else {
                        for (column in 0 until width) luminance[row * width + column] = pixels.get(row * stride + column * step)
                    }
                }
                reader.read(luminance, width, height)
            } catch (_: Exception) {
                return // the reader closed under this frame, or the frame was malformed
            } finally {
                image.close()
            }
            if (scan == Scan.Nothing) return
            if (scan is Scan.Invitation) reading = false
            main.post { deliver(run, scan) }
        }

        /** From the main thread: no more frames; wipe the buffer on this thread, then end it. */
        fun close() {
            reading = false
            handler.post { luminance.fill(0) }
            thread.quitSafely()
        }
    }

    private companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val FRAME_MILLIS = 200L
        const val TIMEOUT_MILLIS = 120_000L
    }
}
