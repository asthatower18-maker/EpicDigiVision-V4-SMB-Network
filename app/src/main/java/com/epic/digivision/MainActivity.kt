package com.epic.digivision

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import android.net.Uri
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.EnumSet
import java.util.concurrent.Executors
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.msfscc.FileAttributes

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var isExitDialogShowing = false
    private var pendingPrintRequest = false
    private val networkExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("epic_network", MODE_PRIVATE) }
    private data class NetworkConfig(val host: String, val share: String, val username: String, val password: String, val domain: String)

    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback ?: return@registerForActivityResult
            filePathCallback = null

            if (result.resultCode != Activity.RESULT_OK || result.data == null) {
                callback.onReceiveValue(null)
                return@registerForActivityResult
            }

            val data = result.data!!
            val uris = mutableListOf<Uri>()

            val clipData = data.clipData
            if (clipData != null) {
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i).uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }

            callback.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
            if (treeUri == null) return@registerForActivityResult

            Thread {
                val rootDoc = DocumentFile.fromTreeUri(this, treeUri)
                val filesArray = JSONArray()
                if (rootDoc != null) {
                    collectFilesRecursively(rootDoc, "", filesArray)
                }
                val jsonPayload = filesArray.toString()

                runOnUiThread {
                    webView.evaluateJavascript(
                        "window.onAndroidFolderSelected && window.onAndroidFolderSelected($jsonPayload)",
                        null
                    )
                }
            }.start()
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        webView = WebView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            setInitialScale(100)
        }
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            useWideViewPort = true
            loadWithOverviewMode = false
            textZoom = 100
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (pendingPrintRequest && view != null) {
                    pendingPrintRequest = false
                    createWebPrintJob(view)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }

                return try {
                    filePickerLauncher.launch(Intent.createChooser(intent, "Select PLT / HPGL / ZIP Files"))
                    true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: android.webkit.JsResult?
            ): Boolean {
                if (isFinishing) {
                    result?.cancel()
                    return true
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("DigiVision")
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { _, _ ->
                        result?.confirm()
                        hideSystemBars()
                    }
                    .setOnCancelListener {
                        result?.cancel()
                        hideSystemBars()
                    }
                    .show()
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackOrCloseRequest()
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
        webView.requestFocus()
    }

    private fun collectFilesRecursively(
        directory: DocumentFile,
        currentPath: String,
        outArray: JSONArray
    ) {
        directory.listFiles().forEach { entry ->
            val entryName = entry.name ?: return@forEach
            val relativePath = if (currentPath.isEmpty()) entryName else "$currentPath/$entryName"

            if (entry.isDirectory) {
                collectFilesRecursively(entry, relativePath, outArray)
            } else if (entry.isFile) {
                val bytes = try {
                    contentResolver.openInputStream(entry.uri)?.use { it.readBytes() }
                } catch (_: Exception) {
                    null
                }
                if (bytes != null) {
                    val fileObj = JSONObject().apply {
                        put("name", entryName)
                        put("relativePath", relativePath)
                        put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    }
                    outArray.put(fileObj)
                }
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun openFolder() {
            runOnUiThread {
                try {
                    folderPickerLauncher.launch(null)
                } catch (_: Exception) {
                    webView.evaluateJavascript(
                        "window.onAndroidFolderError && window.onAndroidFolderError('Folder picker is not available on this device.')",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun openNetworkFolder() {
            runOnUiThread { showNetworkSettingsOrBrowse() }
        }

        @JavascriptInterface
        fun hasFolderPicker(): Boolean = true
    }

    private fun savedConfig() = NetworkConfig(
        prefs.getString("host", "") ?: "",
        prefs.getString("share", "EpicPLT") ?: "EpicPLT",
        prefs.getString("username", "") ?: "",
        "",
        prefs.getString("domain", "CIPL-003355") ?: "CIPL-003355"
    )

    private fun showNetworkSettingsOrBrowse() {
        val c = savedConfig()
        val fields = listOf(
            EditText(this).apply { hint = "PC IP address (e.g. 192.168.1.100)"; setText(c.host); inputType = InputType.TYPE_CLASS_TEXT },
            EditText(this).apply { hint = "Share name (e.g. EpicPLT)"; setText(c.share) },
            EditText(this).apply { hint = "Windows username"; setText(c.username) },
            EditText(this).apply { hint = "Windows password"; setText(c.password); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD },
            EditText(this).apply { hint = "Windows domain / PC name (e.g. CIPL-003355)"; setText(c.domain) }
        )
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(36, 8, 36, 0) }
        fields.forEach { box.addView(it) }
        AlertDialog.Builder(this)
            .setTitle("Windows Network Folder (SMB)")
            .setMessage("Enter the Windows 11 PC shared-folder details. Use the PC IP address, not the \\\\server\\share path.")
            .setView(box)
            .setPositiveButton("Connect & Browse") { _, _ ->
                val cfg = NetworkConfig(fields[0].text.toString().trim(), fields[1].text.toString().trim(), fields[2].text.toString().trim(), fields[3].text.toString(), fields[4].text.toString().trim())
                if (cfg.host.isBlank() || cfg.share.isBlank() || cfg.username.isBlank()) {
                    Toast.makeText(this, "PC IP, share name and username are required.", Toast.LENGTH_LONG).show()
                } else {
                    prefs.edit().putString("host", cfg.host).putString("share", cfg.share).putString("username", cfg.username).putString("domain", cfg.domain).apply()
                    browseNetworkFolder(cfg, "")
                }
            }
            .setNeutralButton("Test Connection") { _, _ ->
                val cfg = NetworkConfig(fields[0].text.toString().trim(), fields[1].text.toString().trim(), fields[2].text.toString().trim(), fields[3].text.toString(), fields[4].text.toString().trim())
                prefs.edit().putString("host", cfg.host).putString("share", cfg.share).putString("username", cfg.username).putString("domain", cfg.domain).apply()
                testSmbConnection(cfg)
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun connectShare(cfg: NetworkConfig): Pair<SMBClient, DiskShare> {
        val client = SMBClient()
        val connection = client.connect(cfg.host)
        val auth = AuthenticationContext(cfg.username, cfg.password.toCharArray(), cfg.domain)
        val session = connection.authenticate(auth)
        val share = session.connectShare(cfg.share) as DiskShare
        return Pair(client, share)
    }

    private fun testSmbConnection(cfg: NetworkConfig) {
        Toast.makeText(this, "Testing SMB connection…", Toast.LENGTH_SHORT).show()
        networkExecutor.execute {
            var client: SMBClient? = null
            try {
                val pair = connectShare(cfg); client = pair.first
                pair.second.close()
                runOnUiThread { AlertDialog.Builder(this).setMessage("Connection successful. Windows shared folder is accessible.").setPositiveButton("OK", null).show() }
            } catch (e: Exception) {
                val details = buildString {
                    append(e.javaClass.simpleName)
                    e.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
                    var cause = e.cause
                    var depth = 0
                    while (cause != null && depth < 4) {
                        append("\nCaused by: ").append(cause.javaClass.simpleName)
                        cause.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
                        cause = cause.cause
                        depth++
                    }
                    append("\n\nCheck: PC IP 172.24.6.138, share EpicPLT, username saifulbappy, domain CIPL-003355, and TCP port 445.")
                }
                runOnUiThread { AlertDialog.Builder(this).setTitle("SMB connection failed").setMessage(details).setPositiveButton("OK", null).show() }
            } finally { try { client?.close() } catch (_: Exception) {} }
        }
    }

    private data class RemoteEntry(val name: String, val directory: Boolean)

    private fun listRemote(cfg: NetworkConfig, path: String): List<RemoteEntry> {
        val (client, share) = connectShare(cfg)
        try {
            return share.list(path).mapNotNull { info ->
                val name = info.fileName
                if (name == "." || name == ".." || name.isBlank()) null
                else RemoteEntry(name, (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L)
            }.sortedWith(compareByDescending<RemoteEntry> { it.directory }.thenBy { it.name.lowercase() })
        } finally { try { share.close() } catch (_: Exception) {}; try { client.close() } catch (_: Exception) {} }
    }

    private fun browseNetworkFolder(cfg: NetworkConfig, path: String) {
        networkExecutor.execute {
            try {
                val entries = listRemote(cfg, path)
                runOnUiThread {
                    val labels = mutableListOf<String>()
                    if (path.isNotEmpty()) labels.add("⬆  .. (Parent folder)")
                    entries.forEach { labels.add((if (it.directory) "📁  " else "📄  ") + it.name) }
                    val title = if (path.isEmpty()) "\\\\${cfg.host}\\${cfg.share}" else path
                    AlertDialog.Builder(this).setTitle(title).setItems(labels.toTypedArray()) { _, which ->
                        if (path.isNotEmpty() && which == 0) browseNetworkFolder(cfg, path.substringBeforeLast('\\', ""))
                        else {
                            val index = which - if (path.isNotEmpty()) 1 else 0
                            val item = entries.getOrNull(index) ?: return@setItems
                            val child = if (path.isEmpty()) item.name else "$path\\${item.name}"
                            if (item.directory) browseNetworkFolder(cfg, child)
                            else Toast.makeText(this, "Select a folder, not an individual file.", Toast.LENGTH_SHORT).show()
                        }
                    }.setPositiveButton("Use This Folder") { _, _ -> loadNetworkFolder(cfg, path) }
                        .setNeutralButton("Connection Settings") { _, _ -> showNetworkSettingsOrBrowse() }
                        .setNegativeButton("Cancel", null).show()
                }
            } catch (e: Exception) {
                runOnUiThread { AlertDialog.Builder(this).setTitle("Cannot browse network folder").setMessage(e.message ?: "Check Windows sharing and network settings.").setPositiveButton("OK", null).show() }
            }
        }
    }

    private fun readRemoteFile(share: DiskShare, path: String): ByteArray {
        val file = share.openFile(path, EnumSet.of(AccessMask.GENERIC_READ), null,
            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
            SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
        try {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteBuffer.allocate(64 * 1024)
            var offset = 0L
            while (true) {
                buffer.clear()
                val count = file.read(buffer, offset)
                if (count <= 0L) break
                out.write(buffer.array(), 0, count.toInt())
                offset += count
            }
            return out.toByteArray()
        } finally { file.close() }
    }

    private fun loadNetworkFolder(cfg: NetworkConfig, root: String) {
        Toast.makeText(this, "Loading PLT files from network…", Toast.LENGTH_SHORT).show()
        networkExecutor.execute {
            var client: SMBClient? = null
            try {
                val pair = connectShare(cfg); client = pair.first
                val results = JSONArray()
                fun walk(path: String, depth: Int) {
                    if (depth > 12) return
                    pair.second.list(path).forEach { info ->
                        val name = info.fileName
                        if (name == "." || name == ".." || name.isBlank()) return@forEach
                        val child = if (path.isEmpty()) name else "$path\\$name"
                        val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                        if (isDir) walk(child, depth + 1)
                        else if (name.substringAfterLast('.', "").lowercase() in setOf("plt", "hpgl", "hpg", "zip")) {
                            val bytes = readRemoteFile(pair.second, child)
                            val obj = JSONObject().put("name", name).put("relativePath", child.replace('\\', '/')).put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                            results.put(obj)
                        }
                    }
                }
                walk(root, 0)
                val payload = results.toString()
                runOnUiThread { webView.evaluateJavascript("window.onAndroidFolderSelected && window.onAndroidFolderSelected($payload)", null) }
            } catch (e: Exception) {
                runOnUiThread { AlertDialog.Builder(this).setTitle("Network folder load failed").setMessage(e.message ?: "Unable to read shared files.").setPositiveButton("OK", null).show() }
            } finally { try { client?.close() } catch (_: Exception) {} }
        }
    }

    private fun createWebPrintJob(view: WebView) {
        val printManager = getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return
        val jobName = "${getString(R.string.app_name)} Document"
        val printAdapter = view.createPrintDocumentAdapter(jobName)
        printManager.print(jobName, printAdapter, PrintAttributes.Builder().build())
    }

    private fun handleBackOrCloseRequest() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            showExitConfirmationDialog()
        }
    }

    private fun showExitConfirmationDialog() {
        if (isExitDialogShowing || isFinishing) return
        isExitDialogShowing = true

        AlertDialog.Builder(this)
            .setTitle("Close App?")
            .setMessage("Are you sure you want to close the app?")
            .setPositiveButton("Close") { _, _ ->
                isExitDialogShowing = false
                finish()
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                isExitDialogShowing = false
                dialog.dismiss()
                hideSystemBars()
            }
            .setOnCancelListener {
                isExitDialogShowing = false
                hideSystemBars()
            }
            .setCancelable(true)
            .show()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBackOrCloseRequest()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
