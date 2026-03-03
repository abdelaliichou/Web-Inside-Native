package fr.istic.sap

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.*
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * JavaScriptBridge — The core bridge between the WebView (JavaScript/TypeScript)
 * and the native Android layer (Kotlin).
 *
 * This class is injected into the WebView via:
 *   webView.addJavascriptInterface(JavaScriptBridge(context, webView), "MPJavaScriptInterface")
 *
 * The web side can then call:
 *   window.MPJavaScriptInterface.functionName(args)
 *
 * Each function annotated with @JavascriptInterface is accessible from JavaScript.
 */
class JavaScriptBridge(
    private val context: Context,
    private val webView: WebView,
    private val activity: FragmentActivity
) {

    companion object {
        const val BRIDGE_NAME = "MPJavaScriptInterface"
        const val FILE_PICK_REQUEST = 1001
    }

    private var mediaPlayer: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var sensorManager: SensorManager? = null
    private var accelerometerListener: SensorEventListener? = null
    private var filePickerCallback: ((Uri?) -> Unit)? = null

    // ─────────────────────────────────────────────
    // 1. DEVICE INFO
    // ─────────────────────────────────────────────

    /**
     * Returns a JSON string with basic device information.
     * JS usage: const info = JSON.parse(window.MPJavaScriptInterface.getDeviceInfo())
     */
    @JavascriptInterface
    fun getDeviceInfo(): String {
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batteryLevel = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

        return JSONObject().apply {
            put("platform", "android")
            put("model", Build.MODEL)
            put("manufacturer", Build.MANUFACTURER)
            put("brand", Build.BRAND)
            put("androidVersion", Build.VERSION.RELEASE)
            put("sdkVersion", Build.VERSION.SDK_INT)
            put("batteryLevel", batteryLevel)
            put("isEmulator", isEmulator())
        }.toString()
    }

    private fun isEmulator(): Boolean {
        return Build.FINGERPRINT.startsWith("generic")
                || Build.FINGERPRINT.startsWith("unknown")
                || Build.MODEL.contains("google_sdk")
                || Build.MODEL.contains("Emulator")
                || Build.MODEL.contains("Android SDK built for x86")
    }

    // ─────────────────────────────────────────────
    // 2. VIBRATION
    // ─────────────────────────────────────────────

    /**
     * Vibrates the device.
     * @param duration Duration in milliseconds (default: 300ms)
     * @param pattern Optional: comma-separated pattern (e.g., "0,200,100,200")
     *
     * JS usage: window.MPJavaScriptInterface.vibrate(500)
     */
    @JavascriptInterface
    fun vibrate(duration: Long) {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager =
                context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibratorManager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(
                VibrationEffect.createOneShot(
                    duration,
                    VibrationEffect.DEFAULT_AMPLITUDE
                )
            )
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(duration)
        }
        sendCallbackToWeb("onVibrateComplete", """{"status":"success","duration":$duration}""")
    }

    /**
     * Vibrates with a custom pattern.
     * @param patternJson JSON array string e.g., "[0, 200, 100, 300]"
     *                    Pattern: [delay, vibrate, pause, vibrate, ...]
     * JS usage: window.MPJavaScriptInterface.vibratePattern("[0,200,100,200]")
     */
    @JavascriptInterface
    fun vibratePattern(patternJson: String) {
        try {
            val arr = org.json.JSONArray(patternJson)
            val pattern = LongArray(arr.length()) { arr.getLong(it) }

            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm =
                    context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }
            sendCallbackToWeb(
                "onVibrateComplete",
                """{"status":"success","pattern":"$patternJson"}"""
            )
        } catch (e: Exception) {
            sendCallbackToWeb(
                "onVibrateComplete",
                """{"status":"error","message":"${e.message}"}"""
            )
        }
    }

    // ─────────────────────────────────────────────
    // 3. BIOMETRIC AUTHENTICATION
    // ─────────────────────────────────────────────

    /**
     * Triggers biometric authentication (fingerprint or face ID).
     * @param title     Title shown in the biometric dialog
     * @param subtitle  Subtitle shown in the dialog
     * @param callbackFn  Name of the JS function to call with the result
     *
     * JS usage: window.MPJavaScriptInterface.authenticateBiometric("Login","Use fingerprint","onBioResult")
     */
    @JavascriptInterface
    fun authenticateBiometric(title: String, subtitle: String, callbackFn: String) {
        val biometricManager = BiometricManager.from(context)

        when (biometricManager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> {
                activity.runOnUiThread {
                    val executor = ContextCompat.getMainExecutor(context)
                    val callback = object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            sendCallbackToWeb(
                                callbackFn,
                                """{"status":"success","message":"Authentication successful"}"""
                            )
                        }

                        override fun onAuthenticationFailed() {
                            sendCallbackToWeb(
                                callbackFn,
                                """{"status":"failed","message":"Authentication failed"}"""
                            )
                        }

                        override fun onAuthenticationError(
                            errorCode: Int,
                            errString: CharSequence
                        ) {
                            sendCallbackToWeb(
                                callbackFn,
                                """{"status":"error","code":$errorCode,"message":"$errString"}"""
                            )
                        }
                    }

                    val promptInfo = BiometricPrompt.PromptInfo.Builder()
                        .setTitle(title)
                        .setSubtitle(subtitle)
                        .setNegativeButtonText("Cancel")
                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                        .build()

                    BiometricPrompt(activity, executor, callback).authenticate(promptInfo)
                }
            }

            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE ->
                sendCallbackToWeb(
                    callbackFn,
                    """{"status":"unavailable","message":"No biometric hardware"}"""
                )

            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
                sendCallbackToWeb(
                    callbackFn,
                    """{"status":"not_enrolled","message":"No biometrics enrolled"}"""
                )

            else ->
                sendCallbackToWeb(
                    callbackFn,
                    """{"status":"error","message":"Biometric not available"}"""
                )
        }
    }

    /**
     * Checks if biometric authentication is available on this device.
     * JS usage: const available = window.MPJavaScriptInterface.isBiometricAvailable()
     */
    @JavascriptInterface
    fun isBiometricAvailable(): String {
        val biometricManager = BiometricManager.from(context)
        return when (biometricManager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS ->
                JSONObject().apply { put("available", true); put("reason", "ready") }.toString()

            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE ->
                JSONObject().apply { put("available", false); put("reason", "no_hardware") }
                    .toString()

            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
                JSONObject().apply { put("available", false); put("reason", "not_enrolled") }
                    .toString()

            else ->
                JSONObject().apply { put("available", false); put("reason", "unknown") }.toString()
        }
    }

    // ─────────────────────────────────────────────
    // 4. CAMERA
    // ─────────────────────────────────────────────

    /**
     * Opens the camera to capture a photo.
     * Result is returned as Base64 string to the specified callback.
     * JS usage: window.MPJavaScriptInterface.openCamera("onCameraResult")
     */
    @JavascriptInterface
    fun openCamera(callbackFn: String) {
        activity.runOnUiThread {
            try {
                val intent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                if (intent.resolveActivity(context.packageManager) != null) {
                    (activity as? MainActivity)?.startCameraForResult(callbackFn)
                } else {
                    sendCallbackToWeb(
                        callbackFn,
                        """{"status":"error","message":"No camera app found"}"""
                    )
                }
            } catch (e: Exception) {
                sendCallbackToWeb(callbackFn, """{"status":"error","message":"${e.message}"}""")
            }
        }
    }

    /**
     * Toggles the flashlight on/off.
     * JS usage: window.MPJavaScriptInterface.toggleFlashlight(true)
     */
    @JavascriptInterface
    fun toggleFlashlight(enable: Boolean) {
        try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cameraManager.cameraIdList[0]
            cameraManager.setTorchMode(cameraId, enable)
            sendCallbackToWeb("onFlashlightChanged", """{"status":"success","enabled":$enable}""")
        } catch (e: Exception) {
            sendCallbackToWeb(
                "onFlashlightChanged",
                """{"status":"error","message":"${e.message}"}"""
            )
        }
    }

    // ─────────────────────────────────────────────
    // 5. AUDIO / SOUND
    // ─────────────────────────────────────────────

    /**
     * Plays a tone directly on the device using ToneGenerator — no network needed, works instantly.
     * @param toneType  One of: "beep" (default), "notify", "error", "dial", "busy"
     * @param duration  Duration in milliseconds (default 500)
     *
     * JS usage: window.MPJavaScriptInterface.playTone("beep", 400)
     *
     * This is the recommended way to play sounds in the demo because it:
     * - Works with no network and no audio files bundled
     * - Is immediate (no buffering)
     * - Uses the DTMF/tone system already on every Android device
     */
    @JavascriptInterface
    fun playTone(toneType: String, duration: Int) {
        activity.runOnUiThread {
            try {
                val toneId = when (toneType) {
                    "notify" -> android.media.ToneGenerator.TONE_PROP_PROMPT
                    "error" -> android.media.ToneGenerator.TONE_PROP_NACK
                    "dial" -> android.media.ToneGenerator.TONE_DTMF_1
                    "busy" -> android.media.ToneGenerator.TONE_SUP_BUSY
                    "alert" -> android.media.ToneGenerator.TONE_PROP_ACK
                    else -> android.media.ToneGenerator.TONE_PROP_BEEP  // "beep"
                }
                val toneGen = android.media.ToneGenerator(AudioManager.STREAM_MUSIC, 90)
                toneGen.startTone(toneId, duration)
                // Release after tone completes
                Handler(Looper.getMainLooper()).postDelayed(
                    { toneGen.release() },
                    (duration + 100).toLong()
                )
                sendCallbackToWeb(
                    "onSoundStateChanged",
                    """{"status":"playing","tone":"$toneType","duration":$duration}"""
                )
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onSoundStateChanged",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

    /**
     * Plays a sound from a URL or bundled asset.
     * NOTE: For remote URLs the device needs network access.
     *       For guaranteed offline playback use playTone() instead.
     *
     * @param source  URL ("https://...") or asset path ("asset://filename.mp3")
     * JS usage: window.MPJavaScriptInterface.playSound("asset://beep.mp3")
     */
    @JavascriptInterface
    fun playSound(source: String) {
        activity.runOnUiThread {
            try {
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer().also { mp ->
                    mp.setOnPreparedListener { player ->
                        player.start()
                        sendCallbackToWeb(
                            "onSoundStateChanged",
                            """{"status":"playing","source":"$source"}"""
                        )
                    }
                    mp.setOnCompletionListener {
                        sendCallbackToWeb("onSoundComplete", """{"status":"completed"}""")
                    }
                    mp.setOnErrorListener { _, what, extra ->
                        sendCallbackToWeb(
                            "onSoundStateChanged",
                            """{"status":"error","message":"MediaPlayer error $what/$extra"}"""
                        )
                        true
                    }

                    if (source.startsWith("asset://")) {
                        val assetName = source.removePrefix("asset://")
                        val afd = context.assets.openFd(assetName)
                        mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                        afd.close()
                    } else {
                        // Remote URL — requires INTERNET permission
                        mp.setDataSource(source)
                    }
                    // prepareAsync() instead of prepare() — never blocks the UI thread
                    mp.prepareAsync()
                }
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onSoundStateChanged",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

    /**
     * Pauses current audio playback.
     * JS usage: window.MPJavaScriptInterface.pauseSound()
     */
    @JavascriptInterface
    fun pauseSound() {
        activity.runOnUiThread {
            mediaPlayer?.let {
                if (it.isPlaying) {
                    it.pause()
                    sendCallbackToWeb("onSoundStateChanged", """{"status":"paused"}""")
                } else {
                    sendCallbackToWeb("onSoundStateChanged", """{"status":"already_paused"}""")
                }
            } ?: sendCallbackToWeb("onSoundStateChanged", """{"status":"no_media"}""")
        }
    }

    /**
     * Resumes paused audio.
     * JS usage: window.MPJavaScriptInterface.resumeSound()
     */
    @JavascriptInterface
    fun resumeSound() {
        activity.runOnUiThread {
            mediaPlayer?.let {
                if (!it.isPlaying) {
                    it.start()
                    sendCallbackToWeb("onSoundStateChanged", """{"status":"playing"}""")
                }
            } ?: sendCallbackToWeb("onSoundStateChanged", """{"status":"no_media"}""")
        }
    }

    /**
     * Stops and releases audio.
     * JS usage: window.MPJavaScriptInterface.stopSound()
     */
    @JavascriptInterface
    fun stopSound() {
        activity.runOnUiThread {
            mediaPlayer?.let {
                it.stop()
                it.release()
                mediaPlayer = null
                sendCallbackToWeb("onSoundStateChanged", """{"status":"stopped"}""")
            } ?: sendCallbackToWeb("onSoundStateChanged", """{"status":"no_media"}""")
        }
    }

    /**
     * Sets device volume (0.0 to 1.0).
     *
     * IMPORTANT: Only call this on pointer/touch RELEASE (onPointerUp / onTouchEnd).
     * Calling on every onChange floods the bridge with hundreds of calls per second,
     * which stacks up evaluateJavascript() calls and crashes the WebView renderer.
     *
     * JS usage: window.MPJavaScriptInterface.setVolume(0.8)
     */
    @JavascriptInterface
    fun setVolume(level: Float) {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetVolume = (level * maxVolume).toInt().coerceIn(0, maxVolume)
            // FLAG_SHOW_UI (1): shows the native Android volume bar so the user gets
            // visual confirmation that the volume actually changed.
            audioManager.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                targetVolume,
                AudioManager.FLAG_SHOW_UI
            )
            // Safe to call sendCallbackToWeb here because setVolume is only triggered
            // by the Apply button (one call), not a continuous slider onChange.
            sendCallbackToWeb(
                "onVolumeChanged",
                """{"status":"success","level":$level,"step":$targetVolume,"max":$maxVolume}"""
            )
        } catch (e: Exception) {
            sendCallbackToWeb("onVolumeChanged", """{"status":"error","message":"${e.message}"}""")
        }
    }

    // ─────────────────────────────────────────────
    // 6. FILE DOWNLOAD
    // ─────────────────────────────────────────────

    /**
     * Downloads a file from a URL and saves it to Downloads folder.
     * @param jsonParams JSON with: { url, filename, mimeType }
     * JS usage: window.MPJavaScriptInterface.downloadFile('{"url":"https://...","filename":"doc.pdf","mimeType":"application/pdf"}')
     */
    @JavascriptInterface
    fun downloadFile(jsonParams: String) {
        try {
            val params = JSONObject(jsonParams)
            val url = params.getString("url")
            val filename = params.optString("filename", "download_${System.currentTimeMillis()}")
            val mimeType = params.optString("mimeType", "*/*")

            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(filename)
                setDescription("Downloading via Bridge Demo")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                setMimeType(mimeType)
                addRequestHeader("User-Agent", "BridgeDemo-Android/1.0")
            }

            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val downloadId = dm.enqueue(request)
            sendCallbackToWeb(
                "onDownloadStarted",
                """{"status":"started","downloadId":$downloadId,"filename":"$filename"}"""
            )
        } catch (e: Exception) {
            sendCallbackToWeb(
                "onDownloadStarted",
                """{"status":"error","message":"${e.message}"}"""
            )
        }
    }

    /**
     * Downloads a Base64-encoded file and saves it to Downloads.
     * @param jsonParams JSON with: { base64, filename, mimeType }
     * JS usage: window.MPJavaScriptInterface.downloadBase64File('{"base64":"...","filename":"file.pdf","mimeType":"application/pdf"}')
     */
    @JavascriptInterface
    fun downloadBase64File(jsonParams: String) {
        try {
            val params = JSONObject(jsonParams)
            val base64Data = params.getString("base64").let {
                if (it.contains(",")) it.substringAfter(",") else it
            }
            val filename = params.optString("filename", "file_${System.currentTimeMillis()}")
            val bytes = Base64.decode(base64Data, Base64.DEFAULT)

            val downloadsDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val file = File(downloadsDir, filename)
            FileOutputStream(file).use { it.write(bytes) }

            sendCallbackToWeb(
                "onDownloadStarted",
                """{"status":"success","filename":"$filename","path":"${file.absolutePath}"}"""
            )
        } catch (e: Exception) {
            sendCallbackToWeb(
                "onDownloadStarted",
                """{"status":"error","message":"${e.message}"}"""
            )
        }
    }

// ─────────────────────────────────────────────
// 7. FILE UPLOAD (File Picker)
// ─────────────────────────────────────────────

    /**
     * Opens the file picker to select a file for upload.
     * @param mimeTypes Comma-separated MIME types (e.g., "image/.,application/pdf")
     * @param callbackFn JS function to receive the result
     * JS usage: window.MPJavaScriptInterface.pickFile("image/.", "onFilePicked")
     */
    @JavascriptInterface
    fun pickFile(mimeTypes: String, callbackFn: String) {
        activity.runOnUiThread {
            (activity as? MainActivity)?.openFilePicker(mimeTypes, callbackFn)
        }
    }

// ─────────────────────────────────────────────
// 8. SHARE
// ─────────────────────────────────────────────

    /**
     * Opens the native Android share sheet.
     * @param jsonParams JSON with: { text, title?, url? }
     * JS usage: window.MPJavaScriptInterface.shareContent('{"text":"Check this out!","title":"Share"}')
     */
    @JavascriptInterface
    fun shareContent(jsonParams: String) {
        try {
            val params = JSONObject(jsonParams)
            val text = params.optString("text", "")
            val title = params.optString("title", "Share")
            val url = params.optString("url", "")

            activity.runOnUiThread {
                val shareText = if (url.isNotEmpty()) "$text\n$url" else text
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, shareText)
                    putExtra(Intent.EXTRA_SUBJECT, title)
                }
                context.startActivity(Intent.createChooser(intent, title))
            }
            sendCallbackToWeb("onShareComplete", """{"status":"opened"}""")
        } catch (e: Exception) {
            sendCallbackToWeb("onShareComplete", """{"status":"error","message":"${e.message}"}""")
        }
    }

// ─────────────────────────────────────────────
// 9. CLIPBOARD
// ─────────────────────────────────────────────

    /**
     * Copies text to the clipboard.
     * JS usage: window.MPJavaScriptInterface.copyToClipboard("Hello World")
     */
    @JavascriptInterface
    fun copyToClipboard(text: String) {
        val clipboard =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("Copied", text)
        clipboard.setPrimaryClip(clip)
        sendCallbackToWeb("onClipboardChanged", """{"status":"success","text":"$text"}""")
    }

    /**
     * Reads text from the clipboard.
     * JS usage: const text = window.MPJavaScriptInterface.readClipboard()
     */
    @JavascriptInterface
    fun readClipboard(): String {
        val clipboard =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        return clipboard.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
    }

// ─────────────────────────────────────────────
// 10. OPEN EXTERNAL URL
// ─────────────────────────────────────────────

    /**
     * Opens a URL in the external browser (not inside the WebView).
     * JS usage: window.MPJavaScriptInterface.openExternalUrl("https://google.com")
     */
    @JavascriptInterface
    fun openExternalUrl(url: String) {
        activity.runOnUiThread {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                context.startActivity(intent)
                sendCallbackToWeb("onExternalUrlOpened", """{"status":"success","url":"$url"}""")
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onExternalUrlOpened",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

// ─────────────────────────────────────────────
// 11. TOAST / SNACKBAR NOTIFICATION
// ─────────────────────────────────────────────

    /**
     * Shows a native Android Toast message.
     * JS usage: window.MPJavaScriptInterface.showToast("Hello from native!")
     */
    @JavascriptInterface
    fun showToast(message: String) {
        activity.runOnUiThread {
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT)
                .show()
        }
    }

// ─────────────────────────────────────────────
// 12. NOTIFICATION PANEL
// ─────────────────────────────────────────────

    /**
     * Pulls down the system notification panel.
     * Uses reflection on StatusBarManager — requires EXPAND_STATUS_BAR permission.
     * JS usage: window.MPJavaScriptInterface.expandNotificationPanel()
     */
    @JavascriptInterface
    fun expandNotificationPanel() {
        try {
            val service = context.getSystemService("statusbar")
            val cls = Class.forName("android.app.StatusBarManager")
            cls.getMethod("expandNotificationsPanel").invoke(service)
            sendCallbackToWeb(
                "onSystemAction",
                """{"status":"success","action":"expandNotifications"}"""
            )
        } catch (e: Exception) {
            sendCallbackToWeb("onSystemAction", """{"status":"error","message":"${e.message}"}""")
        }
    }

    /**
     * Pulls down quick settings (the second swipe panel with toggles).
     * JS usage: window.MPJavaScriptInterface.expandQuickSettings()
     */
    @JavascriptInterface
    fun expandQuickSettings() {
        try {
            val service = context.getSystemService("statusbar")
            val cls = Class.forName("android.app.StatusBarManager")
            cls.getMethod("expandSettingsPanel").invoke(service)
            sendCallbackToWeb(
                "onSystemAction",
                """{"status":"success","action":"expandQuickSettings"}"""
            )
        } catch (e: Exception) {
            sendCallbackToWeb("onSystemAction", """{"status":"error","message":"${e.message}"}""")
        }
    }

// ─────────────────────────────────────────────
// 13. SCREEN / DISPLAY
// ─────────────────────────────────────────────

    /**
     * Sets the screen brightness (0.0 to 1.0).
     * -1.0 restores automatic brightness.
     * JS usage: window.MPJavaScriptInterface.setScreenBrightness(0.5)
     */
    @JavascriptInterface
    fun setScreenBrightness(level: Float) {
        activity.runOnUiThread {
            try {
                val lp = activity.window.attributes
                lp.screenBrightness =
                    if (level < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else level.coerceIn(
                        0f,
                        1f
                    )
                activity.window.attributes = lp
                sendCallbackToWeb("onScreenChanged", """{"status":"success","brightness":$level}""")
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onScreenChanged",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

    /**
     * Keeps the screen on (prevents sleep) or releases the wake lock.
     * JS usage: window.MPJavaScriptInterface.keepScreenOn(true)
     */
    @JavascriptInterface
    fun keepScreenOn(enable: Boolean) {
        activity.runOnUiThread {
            try {
                if (enable) {
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                sendCallbackToWeb("onScreenChanged", """{"status":"success","keepOn":$enable}""")
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onScreenChanged",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

    /**
     * Locks screen orientation to portrait, landscape, or auto.
     * @param mode  "portrait" | "landscape" | "auto"
     * JS usage: window.MPJavaScriptInterface.setOrientation("landscape")
     */
    @JavascriptInterface
    fun setOrientation(mode: String) {
        activity.runOnUiThread {
            activity.requestedOrientation = when (mode) {
                "portrait" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            sendCallbackToWeb("onScreenChanged", """{"status":"success","orientation":"$mode"}""")
        }
    }

    /**
     * Enters full immersive mode (hides status bar + navigation bar).
     * JS usage: window.MPJavaScriptInterface.setImmersiveMode(true)
     */
    @JavascriptInterface
    fun setImmersiveMode(enable: Boolean) {
        activity.runOnUiThread {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val controller = activity.window.insetsController
                    if (enable) {
                        controller?.hide(android.view.WindowInsets.Type.systemBars())
                    } else {
                        controller?.show(android.view.WindowInsets.Type.systemBars())
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val flags = if (enable) {
                        android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    } else {
                        0
                    }
                    @Suppress("DEPRECATION")
                    activity.window.decorView.systemUiVisibility = flags
                }
                sendCallbackToWeb("onScreenChanged", """{"status":"success","immersive":$enable}""")
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onScreenChanged",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

// ─────────────────────────────────────────────
// 14. LOCAL PUSH NOTIFICATION
// ─────────────────────────────────────────────

    /**
     * Posts a local push notification (no server needed).
     * @param jsonParams JSON: { title, body, id? }
     * JS usage: window.MPJavaScriptInterface.showNotification('{"title":"Hello","body":"World"}')
     */
    @JavascriptInterface
    fun showNotification(jsonParams: String) {
        try {
            val params = JSONObject(jsonParams)
            val title = params.optString("title", "Bridge Demo")
            val body = params.optString("body", "")
            val notifId = params.optInt("id", System.currentTimeMillis().toInt())
            val channelId = "bridge_demo_channel"

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

// Create channel (required for Android 8+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "Bridge Demo",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(channel)
            }

// Tap to re-open the app
            val tapIntent = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(tapIntent)
                .setAutoCancel(true)
                .build()

            nm.notify(notifId, notification)
            sendCallbackToWeb("onNotificationSent", """{"status":"success","id":$notifId}""")
        } catch (e: Exception) {
            sendCallbackToWeb(
                "onNotificationSent",
                """{"status":"error","message":"${e.message}"}"""
            )
        }
    }

// ─────────────────────────────────────────────
// 15. OPEN APP / SYSTEM SETTINGS
// ─────────────────────────────────────────────

    /**
     * Opens another installed app by its package name.
     * @param packageName  e.g. "com.google.android.youtube"
     * JS usage: window.MPJavaScriptInterface.openApp("com.google.android.youtube")
     */
    @JavascriptInterface
    fun openApp(packageName: String) {
        activity.runOnUiThread {
            try {
                val intent = context.packageManager.getLaunchIntentForPackage(packageName)
                    ?: throw Exception("App not installed: $packageName")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                sendCallbackToWeb(
                    "onAppOpened",
                    """{"status":"success","package":"$packageName"}"""
                )
            } catch (e: Exception) {
                sendCallbackToWeb("onAppOpened", """{"status":"error","message":"${e.message}"}""")
            }
        }
    }

    /**
     * Opens a specific system settings screen.
     * @param screen  "wifi" | "bluetooth" | "location" | "notifications" | "app" | "battery" | "display" | "main"
     * JS usage: window.MPJavaScriptInterface.openSettings("wifi")
     */
    @JavascriptInterface
    fun openSettings(screen: String) {
        activity.runOnUiThread {
            try {
                val action = when (screen) {
                    "wifi" -> Settings.ACTION_WIFI_SETTINGS
                    "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                    "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
                    "notifications" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
                    "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
                    "display" -> Settings.ACTION_DISPLAY_SETTINGS
                    "app" -> Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                    "sound" -> Settings.ACTION_SOUND_SETTINGS
                    "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                    else -> Settings.ACTION_SETTINGS
                }
                val intent = Intent(action).apply {
                    if (screen == "notifications") {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    }
                    if (screen == "app") {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                sendCallbackToWeb("onSettingsOpened", """{"status":"success","screen":"$screen"}""")
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onSettingsOpened",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

// ─────────────────────────────────────────────
// 16. INTENTS: DIAL / SMS / EMAIL
// ─────────────────────────────────────────────

    /**
     * Opens the phone dialer with a pre-filled number.
     * JS usage: window.MPJavaScriptInterface.openDialer("+33612345678")
     */
    @JavascriptInterface
    fun openDialer(phoneNumber: String) {
        activity.runOnUiThread {
            try {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phoneNumber"))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                sendCallbackToWeb(
                    "onIntentOpened",
                    """{"status":"success","type":"dialer","number":"$phoneNumber"}"""
                )
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onIntentOpened",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

    /**
     * Opens the SMS composer with a pre-filled recipient and message.
     * JS usage: window.MPJavaScriptInterface.openSMS("+33612345678", "Hello!")
     */
    @JavascriptInterface
    fun openSMS(phoneNumber: String, message: String) {
        activity.runOnUiThread {
            try {
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phoneNumber")).apply {
                    putExtra("sms_body", message)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                sendCallbackToWeb("onIntentOpened", """{"status":"success","type":"sms"}""")
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onIntentOpened",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

    /**
     * Opens the email composer.
     * @param jsonParams JSON: { to, subject, body }
     * JS usage: window.MPJavaScriptInterface.openEmail('{"to":"a@b.com","subject":"Hi","body":"..."}')
     */
    @JavascriptInterface
    fun openEmail(jsonParams: String) {
        activity.runOnUiThread {
            try {
                val params = JSONObject(jsonParams)
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(params.optString("to")))
                    putExtra(Intent.EXTRA_SUBJECT, params.optString("subject", ""))
                    putExtra(Intent.EXTRA_TEXT, params.optString("body", ""))
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                sendCallbackToWeb("onIntentOpened", """{"status":"success","type":"email"}""")
            } catch (e: Exception) {
                sendCallbackToWeb(
                    "onIntentOpened",
                    """{"status":"error","message":"${e.message}"}"""
                )
            }
        }
    }

// ─────────────────────────────────────────────
// 17. NETWORK INFO
// ─────────────────────────────────────────────

    /**
     * Returns current network connectivity status.
     * JS usage: const net = JSON.parse(window.MPJavaScriptInterface.getNetworkInfo())
     */
    @JavascriptInterface
    fun getNetworkInfo(): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork
            val caps = cm.getNetworkCapabilities(network)
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val isMobile = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            val isOnline = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val type = when {
                isWifi -> "wifi"
                isMobile -> "mobile"
                else -> "none"
            }
            JSONObject().apply {
                put("online", isOnline)
                put("type", type)
                put("wifi", isWifi)
                put("mobile", isMobile)
            }.toString()
        } catch (e: Exception) {
            """{"online":false,"type":"unknown","error":"${e.message}"}"""
        }
    }

// ─────────────────────────────────────────────
// 18. TEXT TO SPEECH
// ─────────────────────────────────────────────

    /**
     * Speaks text aloud using the device's TTS engine.
     * @param text      The text to speak
     * @param lang      BCP 47 language tag, e.g. "en-US", "fr-FR" (default: device locale)
     * JS usage: window.MPJavaScriptInterface.speak("Hello World", "en-US")
     */
    @JavascriptInterface
    fun speak(text: String, lang: String) {
        activity.runOnUiThread {
            tts?.shutdown()
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val locale = if (lang.isNotEmpty()) {
                        val parts = lang.split("-")
                        if (parts.size >= 2) Locale(parts[0], parts[1]) else Locale(parts[0])
                    } else {
                        Locale.getDefault()
                    }
                    tts?.language = locale
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "bridge_tts")
                    sendCallbackToWeb(
                        "onTTSEvent",
                        """{"status":"speaking","text":"${text.take(40)}","lang":"$lang"}"""
                    )
                } else {
                    sendCallbackToWeb(
                        "onTTSEvent",
                        """{"status":"error","message":"TTS init failed"}"""
                    )
                }
            }
        }
    }

    /**
     * Stops TTS speech immediately.
     * JS usage: window.MPJavaScriptInterface.stopSpeaking()
     */
    @JavascriptInterface
    fun stopSpeaking() {
        tts?.stop()
        sendCallbackToWeb("onTTSEvent", """{"status":"stopped"}""")
    }

// ─────────────────────────────────────────────
// 19. ACCELEROMETER / SENSORS
// ─────────────────────────────────────────────

    /**
     * Reads a single accelerometer snapshot (x, y, z in m/s²).
     * Registers the sensor, reads one value, then immediately unregisters.
     * JS usage: window.MPJavaScriptInterface.getAccelerometer()
     */
    @JavascriptInterface
    fun getAccelerometer() {
        try {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val sensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (sensor == null) {
                sendCallbackToWeb(
                    "onSensorData",
                    """{"status":"unavailable","sensor":"accelerometer"}"""
                )
                return
            }
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val x = event.values[0]
                    val y = event.values[1]
                    val z = event.values[2]
                    sm.unregisterListener(this)
                    sendCallbackToWeb(
                        "onSensorData",
                        """{"status":"success","sensor":"accelerometer","x":$x,"y":$y,"z":$z}"""
                    )
                }

                override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
            }
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        } catch (e: Exception) {
            sendCallbackToWeb("onSensorData", """{"status":"error","message":"${e.message}"}""")
        }
    }

    /**
     * Reads device light sensor (lux value).
     * JS usage: window.MPJavaScriptInterface.getLightSensor()
     */
    @JavascriptInterface
    fun getLightSensor() {
        try {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val sensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT)
            if (sensor == null) {
                sendCallbackToWeb("onSensorData", """{"status":"unavailable","sensor":"light"}""")
                return
            }
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val lux = event.values[0]
                    sm.unregisterListener(this)
                    sendCallbackToWeb(
                        "onSensorData",
                        """{"status":"success","sensor":"light","lux":$lux}"""
                    )
                }

                override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
            }
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        } catch (e: Exception) {
            sendCallbackToWeb("onSensorData", """{"status":"error","message":"${e.message}"}""")
        }
    }

// ─────────────────────────────────────────────
// 20. STORAGE INFO
// ─────────────────────────────────────────────

    /**
     * Returns device storage statistics (total, used, free in MB).
     * JS usage: const s = JSON.parse(window.MPJavaScriptInterface.getStorageInfo())
     */
    @JavascriptInterface
    fun getStorageInfo(): String {
        return try {
            val stat = android.os.StatFs(Environment.getExternalStorageDirectory().path)
            val total = stat.totalBytes / (1024 * 1024)
            val free = stat.availableBytes / (1024 * 1024)
            val used = total - free
// RAM
            val am =
                context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val memInfo = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            val ramTotal = memInfo.totalMem / (1024 * 1024)
            val ramFree = memInfo.availMem / (1024 * 1024)
            JSONObject().apply {
                put("storageTotalMB", total)
                put("storageUsedMB", used)
                put("storageFreeMB", free)
                put("ramTotalMB", ramTotal)
                put("ramFreeMB", ramFree)
                put("ramUsedMB", ramTotal - ramFree)
            }.toString()
        } catch (e: Exception) {
            """{"status":"error","message":"${e.message}"}"""
        }
    }

// ─────────────────────────────────────────────
// 21. SCREEN CAPTURE (Screenshot)
// ─────────────────────────────────────────────

    /**
     * Takes a screenshot of the current WebView content and returns it as Base64.
     * This captures the WebView canvas, not the whole screen.
     * JS usage: window.MPJavaScriptInterface.takeScreenshot("onScreenshot")
     */
    @JavascriptInterface
    fun takeScreenshot(callbackFn: String) {
        activity.runOnUiThread {
            try {
                webView.isDrawingCacheEnabled = true
                val bitmap = android.graphics.Bitmap.createBitmap(webView.drawingCache)
                webView.isDrawingCacheEnabled = false
                val stream = java.io.ByteArrayOutputStream()
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 85, stream)
                val base64 = Base64.encodeToString(stream.toByteArray(), Base64.DEFAULT)
                bitmap.recycle()
                sendCallbackToWeb(
                    callbackFn,
                    """{"status":"success","base64":"data:image/png;base64,$base64","width":${webView.width},"height":${webView.height}}"""
                )
            } catch (e: Exception) {
                sendCallbackToWeb(callbackFn, """{"status":"error","message":"${e.message}"}""")
            }
        }
    }

// ─────────────────────────────────────────────
// 22. KEYBOARD
// ─────────────────────────────────────────────

    /**
     * Shows or hides the soft keyboard.
     * JS usage: window.MPJavaScriptInterface.toggleKeyboard(true)
     */
    @JavascriptInterface
    fun toggleKeyboard(show: Boolean) {
        activity.runOnUiThread {
            val imm =
                context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            if (show) {
                imm.showSoftInput(
                    webView,
                    android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT
                )
            } else {
                imm.hideSoftInputFromWindow(webView.windowToken, 0)
            }
            sendCallbackToWeb(
                "onSystemAction",
                """{"status":"success","action":"keyboard","visible":$show}"""
            )
        }
    }

// ─────────────────────────────────────────────
// 23. APP INFO
// ─────────────────────────────────────────────

    /**
     * Returns whether a specific app is installed on the device.
     * JS usage: const r = JSON.parse(window.MPJavaScriptInterface.isAppInstalled("com.whatsapp"))
     */
    @JavascriptInterface
    fun isAppInstalled(packageName: String): String {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            JSONObject().apply { put("installed", true); put("package", packageName) }.toString()
        } catch (e: Exception) {
            JSONObject().apply { put("installed", false); put("package", packageName) }.toString()
        }
    }

// ─────────────────────────────────────────────
// INTERNAL: Send callback to WebView
// ─────────────────────────────────────────────

    /**
     * Executes a JavaScript function in the WebView with the given JSON payload.
     * This is how Android sends results BACK to the web layer.
     *
     * @param functionName  The JS function name registered in the website
     * @param jsonPayload   JSON string passed as the first argument
     */
    fun sendCallbackToWeb(functionName: String, jsonPayload: String) {
        val js = "if(typeof $functionName === 'function') { $functionName($jsonPayload); }"
        activity.runOnUiThread {
            webView.evaluateJavascript(js, null)
        }
    }

    fun cleanup() {
        mediaPlayer?.release()
        mediaPlayer = null
        tts?.shutdown()
        tts = null
    }
}