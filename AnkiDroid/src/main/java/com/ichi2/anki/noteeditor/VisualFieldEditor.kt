// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.noteeditor

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.WebViewFeature
import com.ichi2.anki.workarounds.SafeWebViewClient
import com.ichi2.anki.workarounds.SafeWebViewLayout
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/** The visual editor works against draft HTML. Saving a note still uses NoteEditorFragment. */
@SuppressLint("ViewConstructor") // Created in code with note-specific callbacks and media access.
internal class VisualFieldEditor(
    context: Context,
    mediaFolder: File,
    private val onFieldChange: (Int, String) -> Unit,
    private val onAttach: (Int) -> Unit,
    private val onInputFocus: () -> Unit,
) : SafeWebViewLayout(context) {
    private val mediaDirectory = mediaFolder.canonicalFile
    private var note = JSONArray()
    private var nextCloze = 0
    private var generation = 0
    private var loaded = false

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureSettings() {
        settings.apply {
            // The page runs bundled code and renders field content through an inert DOM template.
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
        }
    }

    init {
        configureSettings()
        addWebMessageListener("editorDraft", setOf(ORIGIN)) { _, message, _, mainFrame, _ ->
            if (!mainFrame) return@addWebMessageListener
            val event = runCatching { JSONObject(message.data.orEmpty()) }.getOrNull() ?: return@addWebMessageListener
            if (event.optInt("generation", -1) != generation) return@addWebMessageListener
            val index = event.optInt("index", -1)
            val field = note.optJSONObject(index) ?: return@addWebMessageListener
            when (event.optString("action")) {
                "edit" -> {
                    val html = event.optString("html")
                    field.put("html", html)
                    onFieldChange(index, html)
                }
                "attach" -> onAttach(index)
                "focus" -> {
                    focusOnWebView()
                    post { if (isAttachedToWindow && isShown) onInputFocus() }
                }
            }
        }
        setWebViewClient(
            object : SafeWebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ) = true

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse {
                    val url = request.url
                    val parts = url.pathSegments
                    if (url.scheme == "https" && url.host == HOST && parts.size == 2 && parts.first() == "media") {
                        val image =
                            runCatching {
                                val file = File(mediaDirectory, parts[1]).canonicalFile
                                val mime =
                                    MimeTypeMap
                                        .getSingleton()
                                        .getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))
                                if (file.parentFile == mediaDirectory && mime in imageTypes && file.isFile) {
                                    WebResourceResponse(mime, null, file.inputStream())
                                } else {
                                    null
                                }
                            }.getOrNull()
                        if (image != null) return image
                    }
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(byteArrayOf()))
                }

                override fun onPageFinished(
                    webView: WebView,
                    url: String,
                ) {
                    if (url != "$ORIGIN/") return
                    loaded = true
                    renderNote()
                }
            },
        )
        val nonce = UUID.randomUUID().toString()
        val page =
            context.assets
                .open("visual-field-editor.html")
                .bufferedReader()
                .use { it.readText() }
        loadDataWithBaseURL("$ORIGIN/", page.replace("__EDITOR_NONCE__", nonce), "text/html", "UTF-8", null)
    }

    fun setFields(
        fields: List<Pair<String, String>>,
        nextCloze: Int,
    ) {
        generation += 1
        this.nextCloze = nextCloze
        note = JSONArray()
        for ((title, html) in fields) {
            note.put(JSONObject().put("title", title).put("html", html))
        }
        renderNote()
    }

    fun replaceField(
        index: Int,
        html: String,
    ) {
        val field = note.optJSONObject(index) ?: return
        field.put("html", html)
        if (loaded) evaluateJavascript("window.replaceField?.($generation, $index, ${JSONObject.quote(html)})")
    }

    suspend fun insertHtml(
        index: Int,
        html: String,
    ): Boolean {
        if (!loaded || !isAttachedToWindow || index !in 0 until note.length()) return false
        val requestedGeneration = generation
        return suspendCancellableCoroutine { continuation ->
            evaluateJavascript("window.insertAttachmentHtml?.($requestedGeneration, $index, ${JSONObject.quote(html)})") { result ->
                if (continuation.isActive) continuation.resume(isAttachedToWindow && requestedGeneration == generation && result == "true")
            }
        }
    }

    private fun renderNote() {
        if (loaded) evaluateJavascript("window.loadNote?.($note, $nextCloze, $generation)")
    }

    suspend fun flush(): Boolean {
        if (!loaded) return true
        val requestedGeneration = generation
        return suspendCancellableCoroutine { continuation ->
            evaluateJavascript("window.readNote?.($requestedGeneration)") { encoded ->
                if (!continuation.isActive) return@evaluateJavascript
                val fields = runCatching { JSONTokener(encoded).nextValue() as? JSONArray }.getOrNull()
                if (requestedGeneration != generation || fields == null || fields.length() != note.length()) {
                    continuation.resume(false)
                    return@evaluateJavascript
                }
                for (index in 0 until fields.length()) onFieldChange(index, fields.getString(index))
                continuation.resume(true)
            }
        }
    }

    companion object {
        private const val HOST = "editor.ankiroger.invalid"
        private const val ORIGIN = "https://$HOST"
        private val imageTypes =
            setOf("image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp", "image/avif", "image/svg+xml")

        fun isSupported(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    }
}
