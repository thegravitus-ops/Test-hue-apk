package com.gravitus.teststudio

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private lateinit var micBridge: AudioEngineBridge
    private val ioExec = Executors.newSingleThreadExecutor()

    private val importedMedia = ConcurrentHashMap<String, ImportedEntry>()
    private var pendingRole: String = "logo"
    private var pendingMicAfterPermission = false
    private var pendingWebPermissionRequest: PermissionRequest? = null

    // Chunked export file state for huge 1080p videos
    private var chunkedOutFile: File? = null
    private var chunkedFileName: String = ""
    private var chunkedMime: String = "video/mp4"

    private data class ImportedEntry(val file: File, val mime: String, val name: String)

    // 1. OS Runtime Permissions (Mic + Android 13/14 Notifications)
    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micOk = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        pendingWebPermissionRequest?.let { req ->
            if (micOk) req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            else req.deny()
            pendingWebPermissionRequest = null
        }
        if (pendingMicAfterPermission) {
            pendingMicAfterPermission = false
            if (micOk) micBridge.start()
            else sendMicStatus(false, "Microphone permission denied in Android Settings.")
        }
    }

    // 2. OpenDocument Picker (handles erased-background PNG/WebP/HEIC, MP3/M4A/MP4 audio)
    private val docPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        unlockWebUI()
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {}
            handleIncomingUri(uri, pendingRole)
        }
    }

    // 3. Dedicated Samsung Gallery / Music App Intent Picker
    private val legacyPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        unlockWebUI()
        val uri = res.data?.data
        if (res.resultCode == RESULT_OK && uri != null) {
            handleIncomingUri(uri, pendingRole)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)

        micBridge = AudioEngineBridge(
            context = this,
            onBands = { b, l, m, h, rms, peak ->
                val js = String.format(
                    java.util.Locale.US,
                    "window.__onNativeMicFrame&&window.__onNativeMicFrame(%.4f,%.4f,%.4f,%.4f,%.4f,%.4f);",
                    b, l, m, h, rms, peak
                )
                webView.evaluateJavascript(js, null)
            },
            onStatus = { ok, msg -> sendMicStatus(ok, msg) }
        )

        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
                databaseEnabled = true
            }
            isFocusable = true
            isFocusableInTouchMode = true
            addJavascriptInterface(StudioBridge(), "AndroidBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    val uri = request.url
                    // Serve imported images & MP4/MP3 audio on SAME secure HTTPS origin with HTTP Range support!
                    if (uri.host == "appassets.androidplatform.net" && uri.path?.startsWith("/imported/") == true) {
                        val key = uri.lastPathSegment ?: return null
                        val entry = importedMedia[key] ?: return null
                        return serveLocalWithRange(entry, request.requestHeaders["Range"] ?: request.requestHeaders["range"])
                    }
                    return assetLoader.shouldInterceptRequest(uri)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    // Handle Share-to-app intent if app was launched straight from Samsung Music / Gallery
                    handleShareIntent(intent)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    if (!wantsAudio) {
                        request.deny()
                        return
                    }
                    if (ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    } else {
                        pendingWebPermissionRequest = request
                        permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    }
                }
            }
        }

        setContentView(webView)

        // Load over secure HTTPS origin so Web Audio, MediaRecorder, Canvas export & getUserMedia ALL work!
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        handleShareIntent(newIntent)
    }

    override fun onResume() {
        super.onResume()
        // Guarantees touch/tap freeze never lingers after cancelling picker or switching apps!
        unlockWebUI()
    }

    override fun onDestroy() {
        micBridge.stop()
        ioExec.shutdownNow()
        super.onDestroy()
    }

    // S22 Ultra S Pen Hardware Hover Bridge (bypasses One UI WebView swallowed hover events!)
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val tool = event.getToolType(0)
        if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
            val actionName = when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> "move"
                MotionEvent.ACTION_HOVER_EXIT -> "exit"
                else -> null
            }
            if (actionName != null) {
                val loc = IntArray(2)
                webView.getLocationOnScreen(loc)
                val x = event.rawX - loc[0]
                val y = event.rawY - loc[1]
                val density = resources.displayMetrics.density
                val p = event.pressure
                val tilt = event.getAxisValue(MotionEvent.AXIS_TILT)
                val js = String.format(
                    java.util.Locale.US,
                    "window.__onNativeSpenHover&&window.__onNativeSpenHover('%s',%.1f,%.1f,%.2f,%.3f,%.3f,0);",
                    actionName, x, y, density, p, tilt
                )
                webView.evaluateJavascript(js, null)
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // Handle "Share -> Test" or "Open with -> Test" from Samsung Music, Samsung Gallery, or My Files
    private fun handleShareIntent(inIntent: Intent?) {
        inIntent ?: return
        val action = inIntent.action ?: return
        val uri: Uri? = when (action) {
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    inIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    inIntent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            Intent.ACTION_VIEW -> inIntent.data
            else -> null
        }
        if (uri != null) {
            val mime = (inIntent.type ?: contentResolver.getType(uri) ?: "").lowercase()
            val role = when {
                mime.startsWith("audio/") || mime.contains("mp4") || mime.contains("m4a") -> "audio"
                mime.startsWith("image/") -> "logo"
                else -> guessRoleFromName(getDisplayName(uri))
            }
            // Clear action so rotating screen doesn't re-import
            inIntent.action = Intent.ACTION_MAIN
            handleIncomingUri(uri, role)
        }
    }

    private fun guessRoleFromName(name: String): String {
        val l = name.lowercase()
        return if (listOf(".mp3", ".m4a", ".mp4", ".wav", ".aac", ".ogg", ".flac", ".webm").any { l.endsWith(it) }) {
            "audio"
        } else {
            "logo"
        }
    }

    private fun handleIncomingUri(uri: Uri, role: String) {
        ioExec.execute {
            try {
                val mediaDir = File(cacheDir, "media").apply { mkdirs() }
                val displayName = getDisplayName(uri)
                val id = UUID.randomUUID().toString()

                if (role == "audio") {
                    val mimeRaw = (contentResolver.getType(uri) ?: "").lowercase()
                    val ext = when {
                        displayName.endsWith(".mp4", true) || mimeRaw.contains("mp4") -> "mp4"
                        displayName.endsWith(".m4a", true) || mimeRaw.contains("m4a") -> "m4a"
                        displayName.endsWith(".wav", true) -> "wav"
                        displayName.endsWith(".flac", true) -> "flac"
                        displayName.endsWith(".ogg", true) -> "ogg"
                        displayName.endsWith(".aac", true) -> "aac"
                        else -> "mp3"
                    }
                    val outFile = File(mediaDir, "$id.$ext")
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(outFile).use { output -> input.copyTo(output, 64 * 1024) }
                    } ?: return@execute

                    // Serve MP4/M4A containers cleanly as audio/mp4 so Chromium plays/analyzes MP4 audio reliably!
                    val serveMime = when (ext) {
                        "mp4", "m4a" -> "audio/mp4"
                        "wav" -> "audio/wav"
                        "flac" -> "audio/flac"
                        "ogg" -> "audio/ogg"
                        "aac" -> "audio/aac"
                        else -> "audio/mpeg"
                    }
                    val key = "$id.$ext"
                    importedMedia[key] = ImportedEntry(outFile, serveMime, displayName)
                    val safeUrl = "https://appassets.androidplatform.net/imported/$key"
                    notifyJsMedia("audio", safeUrl, displayName)
                } else {
                    // Alpha-preserving decoder: natively handles Samsung Gallery erased-background PNG, WebP, HEIC, AVIF, JPG!
                    val bmp = decodeAnyImageWithAlpha(uri) ?: run {
                        unlockWebUI()
                        return@execute
                    }
                    val scaled = downscaleIfHuge(bmp, 2560)
                    val outFile = File(mediaDir, "$id.png")
                    FileOutputStream(outFile).use { out ->
                        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    if (scaled !== bmp) bmp.recycle()
                    scaled.recycle()

                    val key = "$id.png"
                    importedMedia[key] = ImportedEntry(outFile, "image/png", displayName)
                    val safeUrl = "https://appassets.androidplatform.net/imported/$key"
                    notifyJsMedia(role, safeUrl, displayName)
                }
            } catch (_: Throwable) {
                unlockWebUI()
            }
        }
    }

    private fun decodeAnyImageWithAlpha(uri: Uri): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val src = ImageDecoder.createSource(contentResolver, uri)
                ImageDecoder.decodeBitmap(src) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = true
                }
            } else {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            }
        } catch (_: Throwable) {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        }
    }

    private fun downscaleIfHuge(bmp: Bitmap, maxDim: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val m = maxOf(w, h)
        if (m <= maxDim) return bmp
        val ratio = maxDim.toFloat() / m.toFloat()
        return Bitmap.createScaledBitmap(bmp, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
    }

    private fun serveLocalWithRange(entry: ImportedEntry, rangeHeader: String?): WebResourceResponse {
        val totalLen = entry.file.length()
        val baseHeaders = mutableMapOf(
            "Accept-Ranges" to "bytes",
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-store"
        )
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val parts = rangeHeader.removePrefix("bytes=").split("-")
            val start = parts[0].toLongOrNull() ?: 0L
            val end = if (parts.size > 1 && parts[1].isNotEmpty()) {
                parts[1].toLongOrNull()?.coerceAtMost(totalLen - 1) ?: (totalLen - 1)
            } else {
                totalLen - 1
            }
            val length = (end - start + 1).coerceAtLeast(0L)
            val fis = FileInputStream(entry.file)
            if (start > 0) fis.skip(start)
            val bounded = BoundedInputStream(fis, length)
            baseHeaders["Content-Range"] = "bytes $start-$end/$totalLen"
            baseHeaders["Content-Length"] = length.toString()
            return WebResourceResponse(entry.mime, null, 206, "Partial Content", baseHeaders, bounded)
        }
        baseHeaders["Content-Length"] = totalLen.toString()
        return WebResourceResponse(entry.mime, null, 200, "OK", baseHeaders, FileInputStream(entry.file))
    }

    private class BoundedInputStream(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = super.read()
            if (b != -1) remaining--
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = super.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }
    }

    private fun getDisplayName(uri: Uri): String {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else "media"
            } ?: (uri.lastPathSegment ?: "media")
        } catch (_: Throwable) {
            uri.lastPathSegment ?: "media"
        }
    }

    private fun notifyJsMedia(role: String, url: String, name: String) {
        val qRole = JSONObject.quote(role)
        val qUrl = JSONObject.quote(url)
        val qName = JSONObject.quote(name)
        runOnUiThread {
            webView.evaluateJavascript("window.__onNativeMedia&&window.__onNativeMedia($qRole,$qUrl,$qName);", null)
        }
    }

    private fun sendMicStatus(ok: Boolean, msg: String) {
        val qMsg = JSONObject.quote(msg)
        runOnUiThread {
            webView.evaluateJavascript("window.__onNativeMicStatus&&window.__onNativeMicStatus($ok,$qMsg);", null)
        }
    }

    private fun unlockWebUI() {
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.__unlockUI&&window.__unlockUI();", null)
            }
        }
    }

    private fun saveToMediaStore(sourceFile: File, filename: String, mime: String) {
        val isVideo = mime.startsWith("video/")
        val col = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val relPath = if (isVideo) "${Environment.DIRECTORY_MOVIES}/TestStudio" else "${Environment.DIRECTORY_PICTURES}/TestStudio"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = contentResolver.insert(col, values) ?: return
        contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(sourceFile).use { inp -> inp.copyTo(out, 64 * 1024) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        }
    }

    // ═════════ JAVASCRIPT INTERFACE (`window.AndroidBridge`) ═════════
    inner class StudioBridge {

        @JavascriptInterface
        fun pickMedia(role: String) {
            pendingRole = role
            runOnUiThread {
                val mimes = if (role == "audio") {
                    arrayOf("audio/*", "video/mp4", "audio/mp4", "audio/x-m4a", "application/octet-stream")
                } else {
                    arrayOf("image/*")
                }
                try {
                    docPicker.launch(mimes)
                } catch (_: Throwable) {
                    unlockWebUI()
                }
            }
        }

        @JavascriptInterface
        fun pickFromGallery(role: String) {
            pendingRole = role
            runOnUiThread {
                val intent = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
                    type = "image/*"
                }
                try {
                    legacyPicker.launch(intent)
                } catch (_: ActivityNotFoundException) {
                    pickMedia(role)
                }
            }
        }

        @JavascriptInterface
        fun pickFromMusic() {
            pendingRole = "audio"
            runOnUiThread {
                val intent = Intent(Intent.ACTION_PICK, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
                try {
                    legacyPicker.launch(intent)
                } catch (_: ActivityNotFoundException) {
                    pickMedia("audio")
                }
            }
        }

        @JavascriptInterface
        fun startMic() {
            runOnUiThread {
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    micBridge.start()
                } else {
                    pendingMicAfterPermission = true
                    permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                }
            }
        }

        @JavascriptInterface
        fun stopMic() {
            runOnUiThread { micBridge.stop() }
        }

        @JavascriptInterface
        fun saveExportBase64(base64Data: String, filename: String, mime: String) {
            ioExec.execute {
                try {
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    val tmp = File(cacheDir, "export_${System.currentTimeMillis()}_$filename")
                    tmp.writeBytes(bytes)
                    saveToMediaStore(tmp, filename, mime)
                    tmp.delete()
                } catch (_: Throwable) {}
            }
        }

        @JavascriptInterface
        fun beginExportFile(filename: String, mime: String): Boolean {
            return try {
                chunkedFileName = filename
                chunkedMime = mime
                chunkedOutFile = File(cacheDir, "chunked_${System.currentTimeMillis()}.tmp").apply {
                    if (exists()) delete()
                    createNewFile()
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun appendExportChunk(base64Chunk: String) {
            val f = chunkedOutFile ?: return
            try {
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                FileOutputStream(f, true).use { it.write(bytes) }
            } catch (_: Throwable) {}
        }

        @JavascriptInterface
        fun finishExportFile() {
            val f = chunkedOutFile ?: return
            val name = chunkedFileName
            val mime = chunkedMime
            chunkedOutFile = null
            ioExec.execute {
                try {
                    saveToMediaStore(f, name, mime)
                } finally {
                    f.delete()
                }
            }
        }

        @JavascriptInterface
        fun startBackgroundExport(durationSec: Int) {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                }
                val i = Intent(this@MainActivity, ExportForegroundService::class.java).apply {
                    action = ExportForegroundService.ACTION_START
                }
                ContextCompat.startForegroundService(this@MainActivity, i)
            }
        }

        @JavascriptInterface
        fun updateBackgroundExport(pct: Int) {
            val i = Intent(this, ExportForegroundService::class.java).apply {
                action = ExportForegroundService.ACTION_PROGRESS
                putExtra(ExportForegroundService.EXTRA_PROGRESS, pct)
            }
            startService(i)
        }

        @JavascriptInterface
        fun stopBackgroundExport() {
            val i = Intent(this, ExportForegroundService::class.java).apply {
                action = ExportForegroundService.ACTION_STOP
            }
            startService(i)
        }
    }
}
