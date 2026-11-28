package dev.munia.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowInsets
import android.widget.LinearLayout
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory

/** Decodes QR camera frames locally. MainActivity owns validation and saving. */
class RelayQrActivity : Activity() {
    private lateinit var scanner: DecoratedBarcodeView
    private var previewActive = false

    override fun attachBaseContext(base: Context) = super.attachBaseContext(base.withVoiceAppearance())

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            fail("No camera available. Paste the pairing details instead.")
            return
        }

        val root = column().apply {
            setBackgroundColor(brand.paper)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left + dp(20), bars.top + dp(8), bars.right + dp(20), bars.bottom + dp(14))
                insets
            }
        }
        root.addView(row().apply {
            addView(label("Scan desktop QR", 23f, strong = true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(control("Cancel", brand.surface, brand.slate, brand.line) { finish() })
        })
        root.gap(14)
        root.addView(label("Point the camera at the pairing code in Munia Desktop.", 15f, brand.soft))
        root.gap(14)

        scanner = DecoratedBarcodeView(this).apply {
            setStatusText("")
            barcodeView.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            barcodeView.addStateListener(object : CameraPreview.StateListener {
                override fun previewSized() = Unit
                override fun previewStarted() = Unit
                override fun previewStopped() = Unit
                override fun cameraClosed() = Unit
                override fun cameraError(error: Exception) {
                    if (previewActive && !isFinishing) fail("Could not open the camera. Try again or paste the pairing details.")
                }
            })
            decodeSingle { result ->
                if (!previewActive || isFinishing) return@decodeSingle
                val data = Intent().putExtra(QR_TEXT, result.text.take(MAX_RELAY_JSON_LENGTH + 1))
                setResult(RESULT_OK, data)
                finish()
            }
        }
        root.addView(scanner, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        if (!cameraGranted() && state == null) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION)
        }
    }

    override fun onResume() {
        super.onResume()
        resumePreview()
    }

    override fun onPause() {
        if (previewActive) {
            previewActive = false
            scanner.pause()
        }
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code != CAMERA_PERMISSION) return
        if (cameraGranted()) resumePreview()
        else fail("Camera permission was denied. Paste the pairing details instead.")
    }

    private fun resumePreview() {
        if (!::scanner.isInitialized || !cameraGranted() || previewActive || isFinishing) return
        previewActive = true
        scanner.resume()
    }

    private fun cameraGranted() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun fail(message: String) {
        setResult(RESULT_CANCELED, Intent().putExtra(QR_ERROR, message))
        finish()
    }

    private companion object {
        const val CAMERA_PERMISSION = 1
    }
}

internal const val QR_TEXT = "dev.munia.android.relayQrText"
internal const val QR_ERROR = "dev.munia.android.relayQrError"
