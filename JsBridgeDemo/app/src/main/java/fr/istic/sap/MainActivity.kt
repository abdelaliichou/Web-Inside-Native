package fr.istic.sap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.webkit.*
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

class MainActivity : FragmentActivity() {

    private lateinit var webView: WebView
    private lateinit var bridge: JavaScriptBridge

    // The URL to load in the WebView
    // For production: replace with your actual server URL
    // For local assets: "file:///android_asset/index.html"
    private val webAppUrl = "file:///android_asset/index.html"

    // Stores the pending JS callback name for file-related operations
    private var pendingFileCallbackFn: String? = null
    private var pendingCameraCallbackFn: String? = null

    // ─── Permission Launchers ───────────────────────────────────────────────

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCamera()
        } else {
            pendingCameraCallbackFn?.let { fn ->
                bridge.sendCallbackToWeb(fn, """{"status":"permission_denied","message":"Camera permission denied"}""")
            }
        }
    }

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap ->
        val callbackFn = pendingCameraCallbackFn ?: return@registerForActivityResult
        if (bitmap != null) {
            val stream = java.io.ByteArrayOutputStream()
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, stream)
            val base64 = Base64.encodeToString(stream.toByteArray(), Base64.DEFAULT)
            bridge.sendCallbackToWeb(
                callbackFn,
                """{"status":"success","base64":"data:image/jpeg;base64,$base64","width":${bitmap.width},"height":${bitmap.height}}"""
            )
        } else {
            bridge.sendCallbackToWeb(callbackFn, """{"status":"cancelled"}""")
        }
        pendingCameraCallbackFn = null
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        val callbackFn = pendingFileCallbackFn ?: return@registerForActivityResult
        if (uri != null) {
            try {
                val filename = getFileName(uri)
                val mimeType = contentResolver.getType(uri) ?: "*/*"
                val size = contentResolver.openInputStream(uri)?.available() ?: 0

                // Read file as Base64 for transfer to web layer
                val bytes = contentResolver.openInputStream(uri)?.readBytes()
                val base64 = if (bytes != null) Base64.encodeToString(bytes, Base64.DEFAULT) else ""

                bridge.sendCallbackToWeb(
                    callbackFn,
                    """{"status":"success","filename":"$filename","mimeType":"$mimeType","size":$size,"base64":"$base64","uri":"$uri"}"""
                )
            } catch (e: Exception) {
                bridge.sendCallbackToWeb(callbackFn, """{"status":"error","message":"${e.message}"}""")
            }
        } else {
            bridge.sendCallbackToWeb(callbackFn, """{"status":"cancelled"}""")
        }
        pendingFileCallbackFn = null
    }

    // ─── Lifecycle ──────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BridgeDemoTheme {
                BridgeDemoApp()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        bridge.cleanup()
    }

    // ─── Compose UI ─────────────────────────────────────────────────────────

    @Composable
    fun BridgeDemoApp() {
        var isLoading by remember { mutableStateOf(true) }
        var loadError by remember { mutableStateOf<String?>(null) }

        Scaffold(
            containerColor = Color(0xFF0A0A0F)
        ) { paddingValues ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                // WebView
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            this@MainActivity.webView = this

                            // Initialize the bridge
                            bridge = JavaScriptBridge(ctx, this, this@MainActivity)

                            // Configure WebView settings
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                allowFileAccess = true
                                allowContentAccess = true
                                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                mediaPlaybackRequiresUserGesture = false
                                setSupportMultipleWindows(false)
                                useWideViewPort = true
                                loadWithOverviewMode = true
                                builtInZoomControls = false
                            }

                            // Inject the JavaScript interface
                            // The bridge is accessible in JS as: window.MPJavaScriptInterface
                            addJavascriptInterface(bridge, JavaScriptBridge.BRIDGE_NAME)

                            // Set up WebViewClient for navigation control
                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                    isLoading = true
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    isLoading = false
                                    // Inject platform detection helper
                                    injectPlatformDetection()
                                }

                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) {
                                        loadError = "Error ${error.errorCode}: ${error.description}"
                                        isLoading = false
                                    }
                                }

                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val url = request.url.toString()
                                    // Open external links in browser
                                    return if (!url.startsWith("file://") && !url.startsWith(webAppUrl)) {
                                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                        true
                                    } else {
                                        false
                                    }
                                }
                            }

                            // Set up WebChromeClient for JS alerts, file chooser, etc.
                            webChromeClient = object : WebChromeClient() {
                                override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                                    result.confirm()
                                    return true
                                }

                                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                                    android.util.Log.d("WebBridge", "[JS] ${message.message()}")
                                    return true
                                }

                                override fun onShowFileChooser(
                                    webView: WebView,
                                    filePathCallback: ValueCallback<Array<Uri>>,
                                    fileChooserParams: FileChooserParams
                                ): Boolean {
                                    // Handle native file chooser triggered by <input type="file">
                                    val intent = fileChooserParams.createIntent()
                                    try {
                                        startActivity(intent)
                                    } catch (e: Exception) {
                                        filePathCallback.onReceiveValue(null)
                                    }
                                    return true
                                }

                                override fun onPermissionRequest(request: PermissionRequest) {
                                    // Grant WebRTC/camera permissions to the WebView
                                    request.grant(request.resources)
                                }
                            }

                            // Load the web application
                            loadUrl(webAppUrl)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // Loading indicator
                if (isLoading) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = Color(0xFF00FF88))
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                "Loading Bridge Demo...",
                                color = Color(0xFF00FF88),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }

                // Error screen
                loadError?.let { error ->
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Text("⚠️", style = MaterialTheme.typography.displayMedium)
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Failed to load", color = Color.White,
                                style = MaterialTheme.typography.titleLarge)
                            Text(error, color = Color(0xFFFF4444),
                                style = MaterialTheme.typography.bodySmall)
                            Spacer(modifier = Modifier.height(16.dp))
                            Button(
                                onClick = { webView.reload(); loadError = null },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF00FF88)
                                )
                            ) {
                                Text("Retry", color = Color.Black)
                            }
                        }
                    }
                }
            }
        }
    }

    // ─── Helpers ────────────────────────────────────────────────────────────

    /**
     * Injects a small helper object into JS so the web layer can easily detect
     * its running environment (android/ios/web).
     */
    private fun injectPlatformDetection() {
        val js = """
            window.__NATIVE_PLATFORM__ = 'android';
            window.__BRIDGE_VERSION__ = '1.0.0';
            console.log('[Bridge] Android bridge injected successfully');
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    /**
     * Called from the bridge to start camera capture.
     */
    fun startCameraForResult(callbackFn: String) {
        pendingCameraCallbackFn = callbackFn
        val permission = Manifest.permission.CAMERA
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            launchCamera()
        } else {
            cameraPermissionLauncher.launch(permission)
        }
    }

    private fun launchCamera() {
        cameraLauncher.launch(null)
    }

    /**
     * Called from the bridge to open the file picker.
     */
    fun openFilePicker(mimeTypes: String, callbackFn: String) {
        pendingFileCallbackFn = callbackFn
        // Use first MIME type for GetContent contract
        val firstMime = mimeTypes.split(",").firstOrNull()?.trim() ?: "*/*"
        filePickerLauncher.launch(firstMime)
    }

    private fun getFileName(uri: Uri): String {
        var name = "file_${System.currentTimeMillis()}"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                name = cursor.getString(nameIndex)
            }
        }
        return name
    }
}

// ─── Theme ──────────────────────────────────────────────────────────────────

@Composable
fun BridgeDemoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFF00FF88),
            background = Color(0xFF0A0A0F),
            surface = Color(0xFF141420),
        ),
        content = content
    )
}