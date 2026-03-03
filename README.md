# JS ↔ Native Android Bridge — Complete Demo

A full working demo of **bidirectional communication** between a WebView (JavaScript/TypeScript)
and native Android (Kotlin) using the `JavascriptInterface` bridge.

## Architecture

```
┌──────────────────────────────────────────────────────┐
│  React Website (index.html)                          │
│  ┌────────────────────────────────────────────────┐  │
│  │  window.MPJavaScriptInterface.vibrate(500)     │  │  ← JS → Android
│  │  window.MPJavaScriptInterface.openCamera(...)  │  │
│  │  window.MPJavaScriptInterface.downloadFile()   │  │
│  └────────────────────────────────────────────────┘  │
│                         ▲ ▼                          │
│  ┌────────────────────────────────────────────────┐  │
│  │  JavaScriptBridge.kt (@JavascriptInterface)    │  │  ← Android → JS
│  │  → calls native OS APIs                        │  │
│  │  → returns results via evaluateJavascript()    │  │
│  └────────────────────────────────────────────────┘  │
└──────────────────────────────────────────────────────┘
```

## Features Implemented

| Feature | JS Call | Android API |
|---------|---------|-------------|
| **Vibration** | `vibrate(ms)` | `VibrationEffect` |
| **Vibration Pattern** | `vibratePattern("[0,200,100]")` | `VibrationEffect.createWaveform` |
| **Biometric Auth** | `authenticateBiometric(title, sub, cb)` | `BiometricPrompt` |
| **Check Biometric** | `isBiometricAvailable()` | `BiometricManager` |
| **Camera** | `openCamera(callbackFn)` | `MediaStore.ACTION_IMAGE_CAPTURE` |
| **Flashlight** | `toggleFlashlight(true/false)` | `CameraManager.setTorchMode` |
| **Play Sound** | `playSound(url)` | `MediaPlayer` |
| **Pause Sound** | `pauseSound()` | `MediaPlayer.pause()` |
| **Stop Sound** | `stopSound()` | `MediaPlayer.release()` |
| **Volume** | `setVolume(0.8)` | `AudioManager` |
| **Download File** | `downloadFile(jsonParams)` | `DownloadManager` |
| **Download Base64** | `downloadBase64File(jsonParams)` | `FileOutputStream` |
| **File Picker** | `pickFile(mimeTypes, callbackFn)` | `GetContent` ActivityResult |
| **Share** | `shareContent(jsonParams)` | `Intent.ACTION_SEND` |
| **Clipboard Copy** | `copyToClipboard(text)` | `ClipboardManager` |
| **Clipboard Read** | `readClipboard()` | `ClipboardManager` |
| **Device Info** | `getDeviceInfo()` | `Build`, `BatteryManager` |
| **Toast** | `showToast(message)` | `Toast.makeText()` |
| **Open URL** | `openExternalUrl(url)` | `Intent.ACTION_VIEW` |

## Communication Pattern

### JS → Android (calling native from web)
```typescript
// Pattern used in all 3 Angular apps from the internship:
if (window.MPJavaScriptInterface?.functionName) {
  // platform === 'android'
  window.MPJavaScriptInterface.functionName(args)
  return;
}
if (window.webkit?.messageHandlers?.functionName) {
  // platform === 'ios'
  window.webkit.messageHandlers.functionName.postMessage(args)
  return;
}
// Web fallback
```

### Android → JS (returning results to web)
```kotlin
// In JavaScriptBridge.kt
fun sendCallbackToWeb(functionName: String, jsonPayload: String) {
    val js = "if(typeof $functionName === 'function') { $functionName($jsonPayload); }"
    activity.runOnUiThread {
        webView.evaluateJavascript(js, null)
    }
}
```

## Project Structure

```
bridge-demo/
├── android/
│   ├── build.gradle.kts                         # Project-level Gradle
│   └── app/
│       ├── build.gradle.kts                     # App-level Gradle
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── assets/
│           │   └── index.html                   # ← The React website
│           └── java/com/demo/webbridge/
│               ├── MainActivity.kt              # WebView host + Compose UI
│               └── JavaScriptBridge.kt          # ALL bridge functions
└── README.md
```

## Setup Instructions

### 1. Create a new Android project in Android Studio
- Select **Empty Activity** with **Jetpack Compose**
- Package: `com.demo.webbridge`
- Language: Kotlin, Min SDK: 24

### 2. Copy the files
Replace/create these files in your project:
- `app/src/main/java/com/demo/webbridge/MainActivity.kt`
- `app/src/main/java/com/demo/webbridge/JavaScriptBridge.kt`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/assets/index.html` ← create the `assets/` folder

### 3. Update `app/build.gradle.kts`
Add the dependencies from the provided `build.gradle.kts`.

### 4. Run
The app loads `file:///android_asset/index.html` in a full-screen WebView.
Every button in the website calls a real native Android function.

## Key Files

### `JavaScriptBridge.kt`
The core file. Every `@JavascriptInterface` annotated method is callable from JS.
Register it with:
```kotlin
webView.addJavascriptInterface(bridge, "MPJavaScriptInterface")
```

### `MainActivity.kt`
Hosts the WebView, handles:
- Permissions (camera, storage)
- `ActivityResult` callbacks for camera & file picker
- Bidirectional routing between bridge calls and ActivityResults

### `index.html` (React website)
- Platform detection (`Bridge.isAndroid()`, `Bridge.isIOS()`)
- One card per bridge feature
- Live console showing all `JS→Android` and `Android→JS` messages
- Graceful web fallbacks when bridge is not available

## Testing Without a Device
The website works in a browser too! In web mode:
- A "Simulation Mode" banner is shown
- Each button has a browser fallback (Web Audio, Web Share API, etc.)
- The console shows `[WEB]` prefixed simulated logs

## Adding a New Bridge Function

**1. Add to `JavaScriptBridge.kt`:**
```kotlin
@JavascriptInterface
fun myNewFunction(param: String): String {
    // Do native stuff
    sendCallbackToWeb("onMyResult", """{"status":"success","data":"$param"}""")
    return "synchronous result if needed"
}
```

**2. Call from JavaScript:**
```javascript
window.onMyResult = (result) => {
    console.log('Got result:', result);
};
window.MPJavaScriptInterface.myNewFunction("hello");
```

That's all it takes — the bridge pattern is intentionally simple and scalable.
