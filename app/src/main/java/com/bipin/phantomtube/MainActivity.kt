package com.bipin.phantomtube

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.*

class MainActivity : Activity() {
    data class VideoItem(
        val id: String,
        val title: String,
        val author: String,
        val thumb: String,
        val duration: String
    )

    private val pipedApis = listOf(
        "https://api.piped.private.coffee",
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de"
    )
    private val invidiousApis = listOf(
        "https://inv.nadeko.net",
        "https://yewtu.be",
        "https://invidious.nerdvpn.de"
    )

    private val ui = Handler(Looper.getMainLooper())
    private val thumbCache = LinkedHashMap<String, Bitmap>(20, 0.75f, true)

    private lateinit var topBar: LinearLayout
    private lateinit var catScroll: HorizontalScrollView
    private lateinit var searchInput: EditText
    private lateinit var statusTxt: TextView
    private lateinit var playerCard: LinearLayout
    private lateinit var playerFrame: FrameLayout
    private lateinit var videoView: VideoView
    private lateinit var playingTitle: TextView
    private lateinit var qualBtn: TextView
    private lateinit var fullBtn: TextView
    private lateinit var listScroll: ScrollView
    private lateinit var listBox: LinearLayout
    private lateinit var devBadge: TextView

    private var preferHd = false
    private var isFullscreen = false
    private var currentVideoId = ""
    private var currentVideoTitle = ""

    @Volatile private var currentStreamUrl = ""
    private var proxyServer: ServerSocket? = null
    private var proxyPort = 0
    private lateinit var sslFactory: SSLSocketFactory

    private fun dp(v: Int): Int = Math.round(v * resources.displayMetrics.density)
    private fun card(bg: Int, stroke: Int, rad: Int): GradientDrawable = GradientDrawable().apply {
        setColor(bg)
        cornerRadius = dp(rad).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 21) {
            window.statusBarColor = Color.BLACK
            window.navigationBarColor = Color.BLACK
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setupLegacySsl()
        startLocalProxy()
        buildUi()
        loadSearch("Trending India latest videos")
    }

    private fun setupLegacySsl() {
        try {
            val tm = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?) {}
                override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, tm, SecureRandom())
            sslFactory = Tls12SocketFactory(sc.socketFactory)
            HttpsURLConnection.setDefaultSSLSocketFactory(sslFactory)
            HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        } catch (_: Throwable) {
            sslFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
        }
    }

    private fun startLocalProxy() {
        Thread {
            try {
                val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
                proxyServer = ss
                proxyPort = ss.localPort
                while (!ss.isClosed) {
                    val client = ss.accept()
                    Thread { handleProxyClient(client) }.start()
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private fun handleProxyClient(client: Socket) {
        try {
            client.soTimeout = 15000
            val br = BufferedReader(InputStreamReader(client.getInputStream()))
            var rangeHeader: String? = null
            var line: String?
            while (br.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                if (line!!.lowercase().startsWith("range:")) {
                    rangeHeader = line!!.substring(6).trim()
                }
            }
            val target = currentStreamUrl
            if (target.isEmpty()) {
                client.close()
                return
            }
            val conn = openConn(target).apply {
                if (!rangeHeader.isNullOrEmpty()) setRequestProperty("Range", rangeHeader)
            }
            val code = conn.responseCode
            val cType = conn.contentType ?: "video/mp4"
            val cLen = conn.getHeaderField("Content-Length")
            val cRange = conn.getHeaderField("Content-Range")

            val out = BufferedOutputStream(client.getOutputStream())
            val hdr = StringBuilder()
            hdr.append("HTTP/1.1 ").append(code).append(if (code == 206) " Partial Content\r\n" else " OK\r\n")
            hdr.append("Content-Type: ").append(cType).append("\r\n")
            if (cLen != null) hdr.append("Content-Length: ").append(cLen).append("\r\n")
            if (cRange != null) hdr.append("Content-Range: ").append(cRange).append("\r\n")
            hdr.append("Accept-Ranges: bytes\r\nConnection: close\r\n\r\n")
            out.write(hdr.toString().toByteArray())
            out.flush()

            val inp = if (code in 200..299) conn.inputStream else conn.errorStream
            if (inp != null) {
                val buf = ByteArray(16384)
                var n: Int
                while (inp.read(buf).also { n = it } != -1) {
                    out.write(buf, 0, n)
                }
                out.flush()
                inp.close()
            }
            conn.disconnect()
        } catch (_: Throwable) {
        } finally {
            try { client.close() } catch (_: Throwable) {}
        }
    }

    private fun openConn(urlStr: String): HttpURLConnection {
        val c = URL(urlStr).openConnection() as HttpURLConnection
        if (c is HttpsURLConnection) {
            c.sslSocketFactory = sslFactory
            c.hostnameVerifier = HostnameVerifier { _, _ -> true }
        }
        c.connectTimeout = 12000
        c.readTimeout = 20000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
        return c
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = TextView(this).apply {
            text = "▶ PHANTOM"
            setTextColor(0xFFFF2A55.toInt())
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, dp(10), 0)
        }
        topBar.addView(logo)

        searchInput = EditText(this).apply {
            hint = "Search YouTube..."
            setHintTextColor(0xFF6E7382.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = card(0xFF0E0E14.toInt(), 0xFF262A36.toInt(), 18)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    val q = text.toString().trim()
                    if (q.isNotEmpty()) loadSearch(q)
                    true
                } else false
            }
        }
        topBar.addView(searchInput, LinearLayout.LayoutParams(0, -2, 1f))

        val goBtn = TextView(this).apply {
            text = "GO"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            background = card(0xFFFF2A55.toInt(), 0, 18)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener {
                val q = searchInput.text.toString().trim()
                if (q.isNotEmpty()) loadSearch(q)
            }
        }
        topBar.addView(goBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        root.addView(topBar)

        catScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val catRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cats = listOf(
            "🔥 Trending" to "Trending India latest videos",
            "🎵 Music" to "Hindi new songs 2026",
            "🎬 Movies" to "Hindi dubbed full movie action",
            "💻 Tech" to "Android Termux tech tips Hindi",
            "🎮 Gaming" to "Free Fire Max gameplay"
        )
        for ((label, query) in cats) {
            val chip = TextView(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                background = card(0xFF101018.toInt(), 0xFF262A36.toInt(), 16)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    searchInput.setText("")
                    loadSearch(query)
                }
            }
            catRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        catScroll.addView(catRow)
        root.addView(catScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = card(0xFF0A0A10.toInt(), 0xFF262A36.toInt(), 14)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            visibility = View.GONE
        }
        playerFrame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoView = VideoView(this).apply {
            val mc = MediaController(this@MainActivity)
            mc.setAnchorView(this)
            setMediaController(mc)
            setOnPreparedListener { mp ->
                statusTxt.text = "● Playing (${if (preferHd) "HD" else "Smooth"})"
                mp.start()
            }
            setOnErrorListener { _, what, extra ->
                statusTxt.text = "✗ Player error ($what/$extra)"
                true
            }
        }
        playerFrame.addView(videoView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        playerCard.addView(playerFrame, LinearLayout.LayoutParams(-1, dp(230)))

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(2))
        }
        playingTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
        }
        ctrlRow.addView(playingTitle, LinearLayout.LayoutParams(0, -2, 1f))

        qualBtn = TextView(this).apply {
            text = "360p"
            setTextColor(0xFF00E5FF.toInt())
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = card(0xFF12121A.toInt(), 0xFF00E5FF.toInt(), 12)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                preferHd = !preferHd
                text = if (preferHd) "720p HD" else "360p"
                if (currentVideoId.isNotEmpty()) playVideo(currentVideoId, currentVideoTitle)
            }
        }
        ctrlRow.addView(qualBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })

        fullBtn = TextView(this).apply {
            text = "⛶ FULL"
            setTextColor(Color.BLACK)
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = card(0xFF00FFA5.toInt(), 0, 12)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { toggleFullscreen() }
        }
        ctrlRow.addView(fullBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            background = card(0xFFFF2A55.toInt(), 0, 12)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                if (isFullscreen) toggleFullscreen()
                try { videoView.stopPlayback() } catch (_: Throwable) {}
                playerCard.visibility = View.GONE
            }
        }
        ctrlRow.addView(closeBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
        playerCard.addView(ctrlRow)
        root.addView(playerCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        statusTxt = TextView(this).apply {
            text = "● Loading videos..."
            setTextColor(0xFF00FFA5.toInt())
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
        }
        root.addView(statusTxt, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(6) })

        listScroll = ScrollView(this)
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listScroll.addView(listBox)
        root.addView(listScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        devBadge = TextView(this).apply {
            text = "◈  Crafted by Bipin Kumar"
            setTextColor(0xFF9AA0B4.toInt())
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = card(0xFF0B0B10.toInt(), 0xFF1E293B.toInt(), 20)
            setPadding(dp(14), dp(5), dp(14), dp(5))
        }
        root.addView(devBadge, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(6)
        })

        setContentView(root)
    }

    private fun toggleFullscreen() {
        isFullscreen = !isFullscreen
        if (isFullscreen) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            topBar.visibility = View.GONE
            catScroll.visibility = View.GONE
            listScroll.visibility = View.GONE
            statusTxt.visibility = View.GONE
            devBadge.visibility = View.GONE
            playerCard.layoutParams = LinearLayout.LayoutParams(-1, -1)
            playerFrame.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            fullBtn.text = "EXIT FULL"
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            topBar.visibility = View.VISIBLE
            catScroll.visibility = View.VISIBLE
            listScroll.visibility = View.VISIBLE
            statusTxt.visibility = View.VISIBLE
            devBadge.visibility = View.VISIBLE
            playerCard.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            playerFrame.layoutParams = LinearLayout.LayoutParams(-1, dp(230))
            fullBtn.text = "⛶ FULL"
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun loadSearch(query: String) {
        statusTxt.text = "● Searching: $query..."
        Thread {
            val results = fetchVideosMulti(query)
            ui.post {
                listBox.removeAllViews()
                if (results.isEmpty()) {
                    statusTxt.text = "✗ No videos found. Check internet & retry."
                    return@post
                }
                statusTxt.text = "● ${results.size} videos ready — tap any poster to play"
                for (v in results) addVideoCard(v)
            }
        }.start()
    }

    private fun fetchVideosMulti(query: String): List<VideoItem> {
        val enc = URLEncoder.encode(query, "UTF-8")
        try {
            val yt = searchYouTubeInnerTube(query)
            if (yt.isNotEmpty()) return yt
        } catch (_: Throwable) {}

        for (base in pipedApis) {
            try {
                val txt = httpGet("$base/search?q=$enc&filter=videos")
                val arr = JSONObject(txt).optJSONArray("items") ?: continue
                val list = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val u = o.optString("url", "")
                    if (!u.contains("v=")) continue
                    val id = u.substringAfter("v=").substringBefore("&")
                    list.add(VideoItem(id, o.optString("title", "Video"), o.optString("uploaderName", ""), "https://i.ytimg.com/vi/$id/hqdefault.jpg", formatSec(o.optInt("duration", 0))))
                    if (list.size >= 18) break
                }
                if (list.isNotEmpty()) return list
            } catch (_: Throwable) {}
        }
        return emptyList()
    }

    private fun searchYouTubeInnerTube(query: String): List<VideoItem> {
        val body = JSONObject().apply {
            put("query", query)
            put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "WEB")
                .put("clientVersion", "2.20240726.00.00")
                .put("hl", "en")
                .put("gl", "IN")
            ))
        }.toString()
        val resp = httpPost("https://www.youtube.com/youtubei/v1/search", body)
        val list = mutableListOf<VideoItem>()
        val seen = HashSet<String>()
        extractVideoRenderers(JSONObject(resp), list, seen)
        return list
    }

    private fun extractVideoRenderers(node: Any?, out: MutableList<VideoItem>, seen: HashSet<String>) {
        if (node == null || out.size >= 18) return
        if (node is JSONObject) {
            if (node.has("videoRenderer")) {
                val vr = node.getJSONObject("videoRenderer")
                val id = vr.optString("videoId", "")
                if (id.isNotEmpty() && seen.add(id)) {
                    val title = vr.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text", "Video") ?: "Video"
                    val author = vr.optJSONObject("ownerText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text", "YouTube") ?: "YouTube"
                    val dur = vr.optJSONObject("lengthText")?.optString("simpleText", "") ?: ""
                    out.add(VideoItem(id, title, author, "https://i.ytimg.com/vi/$id/hqdefault.jpg", dur))
                }
                return
            }
            val keys = node.keys()
            while (keys.hasNext()) extractVideoRenderers(node.opt(keys.next()), out, seen)
        } else if (node is JSONArray) {
            for (i in 0 until node.length()) extractVideoRenderers(node.opt(i), out, seen)
        }
    }

    // BIG YouTube-Style Full-Width Poster Card
    private fun addVideoCard(v: VideoItem) {
        val cardView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = card(0xFF0E0E14.toInt(), 0xFF1F2430.toInt(), 14)
            setPadding(dp(8), dp(8), dp(8), dp(10))
            setOnClickListener { playVideo(v.id, v.title) }
        }

        val thumbWrap = FrameLayout(this)
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF181822.toInt())
        }
        thumbWrap.addView(iv, FrameLayout.LayoutParams(-1, dp(210)))

        if (v.duration.isNotEmpty()) {
            val durBadge = TextView(this).apply {
                text = v.duration
                setTextColor(Color.WHITE)
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                background = card(0xCC000000.toInt(), 0, 6)
                setPadding(dp(7), dp(3), dp(7), dp(3))
            }
            val dlp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(8)
                bottomMargin = dp(8)
            }
            thumbWrap.addView(durBadge, dlp)
        }
        cardView.addView(thumbWrap, LinearLayout.LayoutParams(-1, dp(210)))
        loadThumb(v.thumb, iv)

        val t = TextView(this).apply {
            text = v.title
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
        }
        val sub = TextView(this).apply {
            text = v.author
            setTextColor(0xFF9AA0B4.toInt())
            textSize = 12f
            maxLines = 1
        }
        cardView.addView(t, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        cardView.addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })

        listBox.addView(cardView, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun loadThumb(url: String, iv: ImageView) {
        thumbCache[url]?.let { iv.setImageBitmap(it); return }
        Thread {
            try {
                val c = openConn(url)
                val bmp = BitmapFactory.decodeStream(c.inputStream)
                c.disconnect()
                if (bmp != null) {
                    synchronized(thumbCache) {
                        if (thumbCache.size > 20) thumbCache.remove(thumbCache.keys.first())
                        thumbCache[url] = bmp
                    }
                    ui.post { iv.setImageBitmap(bmp) }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private fun playVideo(videoId: String, title: String) {
        currentVideoId = videoId
        currentVideoTitle = title
        playerCard.visibility = View.VISIBLE
        playingTitle.text = title
        statusTxt.text = "● Fetching stream (iOS / HLS / Embedded)..."
        try { videoView.stopPlayback() } catch (_: Throwable) {}

        Thread {
            val streamUrl = resolveStreamUrl(videoId)
            ui.post {
                if (streamUrl.isNullOrEmpty()) {
                    statusTxt.text = "✗ Stream unavailable. Try another video."
                    return@post
                }
                val isHls = streamUrl.contains(".m3u8") || streamUrl.contains("manifest/hls")
                val playUri = if (isHls) {
                    streamUrl
                } else {
                    currentStreamUrl = streamUrl
                    if (proxyPort > 0) "http://127.0.0.1:$proxyPort/play?t=${System.currentTimeMillis()}" else streamUrl
                }
                statusTxt.text = "● Buffering ${if (isHls) "HLS" else "MP4"} stream..."
                videoView.setVideoURI(Uri.parse(playUri))
                videoView.requestFocus()
                videoView.start()
            }
        }.start()
    }

    private fun resolveStreamUrl(videoId: String): String? {
        // 1) YouTube iOS Client (returns direct HLS manifest + MP4 without PO token!)
        try {
            val body = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().put("client", JSONObject()
                    .put("clientName", "IOS")
                    .put("clientVersion", "19.45.4")
                    .put("deviceMake", "Apple")
                    .put("deviceModel", "iPhone16,2")
                    .put("osName", "iPhone")
                    .put("osVersion", "18.0.1.22A3370")
                    .put("hl", "en")
                    .put("gl", "IN")
                ))
            }.toString()
            val resp = httpPost("https://www.youtube.com/youtubei/v1/player", body, "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_0_1 like Mac OS X)")
            extractFromPlayerJson(resp)?.let { return it }
        } catch (_: Throwable) {}

        // 2) YouTube TV Embedded Client
        try {
            val body = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().apply {
                    put("client", JSONObject()
                        .put("clientName", "TVHTML5_SIMPLY_EMBEDDED_PLAYER")
                        .put("clientVersion", "2.0")
                        .put("hl", "en")
                        .put("gl", "IN")
                    )
                    put("thirdParty", JSONObject().put("embedUrl", "https://www.youtube.com"))
                })
            }.toString()
            val resp = httpPost("https://www.youtube.com/youtubei/v1/player", body)
            extractFromPlayerJson(resp)?.let { return it }
        } catch (_: Throwable) {}

        // 3) YouTube Android VR Client
        try {
            val body = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().put("client", JSONObject()
                    .put("clientName", "ANDROID_VR")
                    .put("clientVersion", "1.60.19")
                    .put("androidSdkVersion", 32)
                    .put("hl", "en")
                    .put("gl", "IN")
                ))
            }.toString()
            val resp = httpPost("https://www.youtube.com/youtubei/v1/player", body, "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip")
            extractFromPlayerJson(resp)?.let { return it }
        } catch (_: Throwable) {}

        // 4) Piped API Fallback
        for (base in pipedApis) {
            try {
                val j = JSONObject(httpGet("$base/streams/$videoId"))
                val hls = j.optString("hls", "")
                if (hls.isNotEmpty()) return hls
                val vs = j.optJSONArray("videoStreams") ?: continue
                for (i in 0 until vs.length()) {
                    val s = vs.getJSONObject(i)
                    if (!s.optBoolean("videoOnly", true) && s.optString("url", "").isNotEmpty()) {
                        return s.getString("url")
                    }
                }
            } catch (_: Throwable) {}
        }

        // 5) Invidious API Fallback
        for (base in invidiousApis) {
            try {
                val j = JSONObject(httpGet("$base/api/v1/videos/$videoId"))
                val fs = j.optJSONArray("formatStreams") ?: continue
                for (i in 0 until fs.length()) {
                    val u = fs.getJSONObject(i).optString("url", "")
                    if (u.isNotEmpty()) return u
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    private fun extractFromPlayerJson(resp: String): String? {
        val sd = JSONObject(resp).optJSONObject("streamingData") ?: return null
        val formats = sd.optJSONArray("formats")
        if (formats != null) {
            var best360: String? = null
            var best720: String? = null
            for (i in 0 until formats.length()) {
                val f = formats.getJSONObject(i)
                val u = f.optString("url", "")
                val mime = f.optString("mimeType", "")
                if (u.isEmpty() || !mime.contains("video/mp4")) continue
                val h = f.optInt("height", 360)
                if (h >= 720) best720 = u
                else if (best360 == null || h >= 360) best360 = u
            }
            val chosen = if (preferHd) (best720 ?: best360) else (best360 ?: best720)
            if (!chosen.isNullOrEmpty()) return chosen
        }
        val hls = sd.optString("hlsManifestUrl", "")
        if (hls.isNotEmpty()) return hls
        return null
    }

    private fun httpGet(urlStr: String): String {
        val c = openConn(urlStr)
        val txt = c.inputStream.bufferedReader().readText()
        c.disconnect()
        return txt
    }

    private fun httpPost(urlStr: String, body: String, ua: String? = null): String {
        val c = openConn(urlStr).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            if (ua != null) setRequestProperty("User-Agent", ua)
            doOutput = true
        }
        c.outputStream.use { it.write(body.toByteArray()) }
        val txt = c.inputStream.bufferedReader().readText()
        c.disconnect()
        return txt
    }

    private fun formatSec(sec: Int): String {
        if (sec <= 0) return ""
        val m = sec / 60
        val s = sec % 60
        return String.format("%d:%02d", m, s)
    }

    override fun onBackPressed() {
        if (isFullscreen) {
            toggleFullscreen()
        } else if (playerCard.visibility == View.VISIBLE) {
            try { videoView.stopPlayback() } catch (_: Throwable) {}
            playerCard.visibility = View.GONE
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { proxyServer?.close() } catch (_: Throwable) {}
    }

    class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private val protocols = arrayOf("TLSv1.2", "TLSv1.1", "TLSv1")
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket = patch(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int): Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = patch(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = patch(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = patch(delegate.createSocket(address, port, localAddress, localPort))
        private fun patch(s: Socket): Socket {
            if (s is SSLSocket) {
                try { s.enabledProtocols = protocols } catch (_: Throwable) {}
            }
            return s
        }
    }
}
