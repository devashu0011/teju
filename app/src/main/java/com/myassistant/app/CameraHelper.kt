package com.myassistant.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.provider.MediaStore
import android.view.Gravity
import android.view.WindowManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Takes photos and videos straight from the assistant, with a small floating
 * preview so you can see the shot. Files are saved to Pictures/Teju and Movies/Teju.
 */
class CameraHelper(private val svc: LifecycleService) {
    private val wm = svc.getSystemService(WindowManager::class.java)
    private val mainExecutor = ContextCompat.getMainExecutor(svc)
    private var previewView: PreviewView? = null
    private var recording: Recording? = null
    private var stopSignal: CompletableDeferred<Unit>? = null

    val isRecording get() = recording != null

    private suspend fun provider(): ProcessCameraProvider = suspendCancellableCoroutine<ProcessCameraProvider> { cont ->
        val f = ProcessCameraProvider.getInstance(svc)
        f.addListener({
            try { cont.resume(f.get()) } catch (e: Exception) { cont.resumeWithException(e) }
        }, mainExecutor)
    }

    private fun selector(front: Boolean) =
        if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

    private fun showPreview(): PreviewView {
        hidePreview()
        val d = svc.resources.displayMetrics.density
        val pv = PreviewView(svc)
        val lp = WindowManager.LayoutParams(
            (240 * d).toInt(), (320 * d).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = (90 * d).toInt() }
        try { wm.addView(pv, lp) } catch (_: Exception) {}
        previewView = pv
        return pv
    }

    private fun hidePreview() {
        previewView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        previewView = null
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    suspend fun takePhoto(front: Boolean, beforeShot: suspend () -> Unit): Uri? {
        val p = provider()
        val pv = showPreview()
        try {
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
            p.unbindAll()
            p.bindToLifecycle(svc, selector(front), preview, capture)
            beforeShot()
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "Teju_${stamp()}.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Teju")
            }
            val opts = ImageCapture.OutputFileOptions.Builder(
                svc.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ).build()
            return suspendCancellableCoroutine<Uri?> { cont ->
                capture.takePicture(opts, mainExecutor, object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(output: ImageCapture.OutputFileResults) { cont.resume(output.savedUri) }
                    override fun onError(exception: ImageCaptureException) { cont.resumeWithException(exception) }
                })
            }
        } finally {
            p.unbindAll()
            hidePreview()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun recordVideo(front: Boolean, maxSeconds: Int, onStarted: () -> Unit): Uri? {
        val p = provider()
        val pv = showPreview()
        val stop = CompletableDeferred<Unit>()
        stopSignal = stop
        try {
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
                .build()
            val videoCapture = VideoCapture.withOutput(recorder)
            p.unbindAll()
            p.bindToLifecycle(svc, selector(front), preview, videoCapture)

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "Teju_${stamp()}.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/Teju")
            }
            val out = MediaStoreOutputOptions.Builder(svc.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                .setContentValues(values).build()

            val done = CompletableDeferred<Uri?>()
            var pending = recorder.prepareRecording(svc, out)
            if (ContextCompat.checkSelfPermission(svc, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                pending = pending.withAudioEnabled()
            recording = pending.start(mainExecutor) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    val uri = event.outputResults.outputUri
                    done.complete(if (uri == Uri.EMPTY) null else uri)
                }
            }
            onStarted()
            withTimeoutOrNull(maxSeconds * 1000L) { stop.await() }
            recording?.stop()
            recording = null
            return withTimeoutOrNull(8000) { done.await() }
        } finally {
            stopSignal = null
            recording?.stop()
            recording = null
            p.unbindAll()
            hidePreview()
        }
    }

    fun stopRecording(): Boolean {
        val s = stopSignal ?: return false
        s.complete(Unit)
        return true
    }
}
