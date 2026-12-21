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
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.*
import java.net.*
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.*

class MainActivity : Activity() {
    data class VideoItem(
        val url: String,
        val title: String,
        val author: String,
        val thumb: String,
        val duration: String
    )

    private val ui = Handler(Looper.getMainLooper())
    private val thumbCache = LinkedHashMap<String, Bitmap>(24, 0.75f, true)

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
    private lateinit var loadMoreBtn: TextView
    private lateinit var devBadge: TextView

    private var preferHd = false
    private var isFullscreen = false
    private var currentVideoUrl = ""
    private var currentVideoTitle = ""
    private var activeExtractor: SearchExtractor? = null
    private var nextPage: Page? = null

    @Volatile private var currentStreamUrl = ""
    private var proxyServer: ServerSocket? = null
    private var proxyPort = 0
    private lateinit var okHttp: OkHttpClient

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
        initNetworkAndNewPipe()
        startLocalProxy()
        buildUi()
        loadSearch("Trending India latest videos")
    }

    private fun initNetworkAndNewPipe() {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
        val tlsFactory = Tls12SocketFactory(sc.socketFactory)

        okHttp = OkHttpClient.Builder()
            .sslSocketFactory(tlsFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        NewPipe.init(object : Downloader() {
            override fun execute(request: Request): Response {
                val rb = okhttp3.Request.Builder()
                    .url(request.url())
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; rv:128.0) Gecko/20100101 Firefox/128.0")
                for ((k, vals) in request.headers()) {
                    for (v in vals) rb.addHeader(k, v)
                }
                val data = request.dataToSend()
                val body = data?.toRequestBody(null)
                when (request.httpMethod().uppercase()) {
                    "POST" -> rb.post(body ?: ByteArray(0).toRequestBody(null))
                    "HEAD" -> rb.head()
                    else -> rb.get()
                }
                okHttp.newCall(rb.build()).execute().use { resp ->
                    val respBody = resp.body?.string() ?: ""
                    return Response(resp.code, resp.message, resp.headers.toMultimap(), respBody, resp.request.url.toString())
                }
            }
        })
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
            client.soTimeout = 20000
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
            val rb = okhttp3.Request.Builder()
                .url(target)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
            if (!rangeHeader.isNullOrEmpty()) rb.header("Range", rangeHeader)

            okHttp.newCall(rb.build()).execute().use { resp ->
                val code = resp.code
                val cType = resp.header("Content-Type") ?: "video/mp4"
                val cLen = resp.header("Content-Length")
                val cRange = resp.header("Content-Range")

                val out = BufferedOutputStream(client.getOutputStream())
                val hdr = StringBuilder()
                hdr.append("HTTP/1.1 ").append(code).append(if (code == 206) " Partial Content\r\n" else " OK\r\n")
                hdr.append("Content-Type: ").append(cType).append("\r\n")
                if (cLen != null) hdr.append("Content-Length: ").append(cLen).append("\r\n")
                if (cRange != null) hdr.append("Content-Range: ").append(cRange).append("\r\n")
                hdr.append("Accept-Ranges: bytes\r\nConnection: close\r\n\r\n")
                out.write(hdr.toString().toByteArray())
                out.flush()

                resp.body?.byteStream()?.use { inp ->
                    val buf = ByteArray(16384)
                    var n: Int
                    while (inp.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { client.close() } catch (_: Throwable) {}
        }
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
            "🎬 Movies" to "Hindi dubbed full movie",
            "🎵 Music" to "Hindi new songs",
            "💻 Tech" to "Android tech tips Hindi",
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
                statusTxt.text = "● Playing (${if (preferHd) "720p HD" else "360p Smooth"})"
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
                if (currentVideoUrl.isNotEmpty()) playVideo(currentVideoUrl, currentVideoTitle)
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
            text = "● Loading NewPipe Engine..."
            setTextColor(0xFF00FFA5.toInt())
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
        }
        root.addView(statusTxt, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(6) })

        listScroll = ScrollView(this)
        val innerWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        loadMoreBtn = TextView(this).apply {
            text = "⬇ LOAD MORE VIDEOS"
            setTextColor(Color.BLACK)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = card(0xFF00E5FF.toInt(), 0, 18)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.GONE
            setOnClickListener { loadNextPage() }
        }
        innerWrap.addView(listBox)
        innerWrap.addView(loadMoreBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(12) })
        listScroll.addView(innerWrap)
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
        loadMoreBtn.visibility = View.GONE
        listBox.removeAllViews()
        Thread {
            try {
                val extractor = ServiceList.YouTube.getSearchExtractor(query)
                extractor.fetchPage()
                val page = extractor.initialPage
                activeExtractor = extractor
                nextPage = page.nextPage
                val items = page.items.filterIsInstance<StreamInfoItem>().map { toVideoItem(it) }
                ui.post {
                    if (items.isEmpty()) {
                        statusTxt.text = "✗ No videos found."
                    } else {
                        for (v in items) addVideoCard(v)
                        statusTxt.text = "● ${listBox.childCount} videos loaded — tap any to play"
                        loadMoreBtn.visibility = if (Page.isValid(nextPage)) View.VISIBLE else View.GONE
                        listScroll.scrollTo(0, 0)
                    }
                }
            } catch (e: Throwable) {
                ui.post { statusTxt.text = "✗ Search error: ${e.message?.take(70)}" }
            }
        }.start()
    }

    private fun loadNextPage() {
        val ext = activeExtractor ?: return
        val np = nextPage ?: return
        loadMoreBtn.text = "LOADING MORE..."
        Thread {
            try {
                val page = ext.getPage(np)
                nextPage = page.nextPage
                val items = page.items.filterIsInstance<StreamInfoItem>().map { toVideoItem(it) }
                ui.post {
                    for (v in items) addVideoCard(v)
                    statusTxt.text = "● ${listBox.childCount} videos loaded"
                    loadMoreBtn.text = "⬇ LOAD MORE VIDEOS"
                    loadMoreBtn.visibility = if (Page.isValid(nextPage)) View.VISIBLE else View.GONE
                }
            } catch (e: Throwable) {
                ui.post {
                    loadMoreBtn.text = "⬇ LOAD MORE VIDEOS"
                    statusTxt.text = "✗ Load more error: ${e.message?.take(60)}"
                }
            }
        }.start()
    }

    private fun toVideoItem(it: StreamInfoItem): VideoItem {
        val thumb = it.thumbnails.lastOrNull()?.url ?: ""
        return VideoItem(it.url, it.name ?: "Video", it.uploaderName ?: "YouTube", thumb, formatSec(it.duration))
    }

    private fun addVideoCard(v: VideoItem) {
        val cardView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = card(0xFF0E0E14.toInt(), 0xFF1F2430.toInt(), 14)
            setPadding(dp(8), dp(8), dp(8), dp(10))
            setOnClickListener { playVideo(v.url, v.title) }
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
            thumbWrap.addView(durBadge, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(8)
                bottomMargin = dp(8)
            })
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
        if (url.isEmpty()) return
        thumbCache[url]?.let { iv.setImageBitmap(it); return }
        Thread {
            try {
                okHttp.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { resp ->
                    val bmp = BitmapFactory.decodeStream(resp.body?.byteStream())
                    if (bmp != null) {
                        synchronized(thumbCache) {
                            if (thumbCache.size > 24) thumbCache.remove(thumbCache.keys.first())
                            thumbCache[url] = bmp
                        }
                        ui.post { iv.setImageBitmap(bmp) }
                    }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private fun playVideo(videoUrl: String, title: String) {
        currentVideoUrl = videoUrl
        currentVideoTitle = title
        playerCard.visibility = View.VISIBLE
        playingTitle.text = title
        statusTxt.text = "● Unlocking stream via NewPipe Engine..."
        try { videoView.stopPlayback() } catch (_: Throwable) {}

        Thread {
            try {
                val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
                val streams = info.videoStreams.filter { !it.content.isNullOrEmpty() }
                val mp4s = streams.filter { (it.format?.mimeType ?: "").contains("mp4", true) }
                val pool = if (mp4s.isNotEmpty()) mp4s else streams

                val chosen = if (preferHd) {
                    pool.firstOrNull { it.resolution.contains("720") } ?: pool.firstOrNull()
                } else {
                    pool.firstOrNull { it.resolution.contains("360") } ?: pool.firstOrNull()
                }

                val streamUrl = chosen?.content ?: info.hlsUrl
                if (streamUrl.isNullOrEmpty()) {
                    ui.post { statusTxt.text = "✗ No playable stream found." }
                    return@Thread
                }

                ui.post {
                    val isHls = streamUrl.contains(".m3u8") || streamUrl.contains("manifest/hls")
                    val playUri = if (isHls) {
                        streamUrl
                    } else {
                        currentStreamUrl = streamUrl
                        if (proxyPort > 0) "http://127.0.0.1:$proxyPort/play?t=${System.currentTimeMillis()}" else streamUrl
                    }
                    statusTxt.text = "● Buffering ${chosen?.resolution ?: "stream"}..."
                    videoView.setVideoURI(Uri.parse(playUri))
                    videoView.requestFocus()
                    videoView.start()
                }
            } catch (e: Throwable) {
                ui.post { statusTxt.text = "✗ Stream error: ${e.message?.take(75)}" }
            }
        }.start()
    }

    private fun formatSec(sec: Long): String {
        if (sec <= 0) return ""
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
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
