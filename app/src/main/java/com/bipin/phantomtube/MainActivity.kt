package com.bipin.phantomtube
import android.app.AlertDialog
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.ScrollView
import android.widget.Toast
import org.json.JSONObject
import android.graphics.Rect
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import com.google.android.exoplayer2.DefaultLoadControl
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.ext.okhttp.OkHttpDataSource
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory
import com.google.android.exoplayer2.ui.AspectRatioFrameLayout
import com.google.android.exoplayer2.ui.PlayerView
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.net.InetAddress
import java.net.Socket
import java.net.URLEncoder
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
        val duration: String,
        val views: Long
    )

    private val ui = Handler(Looper.getMainLooper())
    private val thumbCache = LinkedHashMap<String, Bitmap>(16, 0.75f, true)

    private lateinit var okHttp: OkHttpClient
    private var exoPlayer: ExoPlayer? = null

    private lateinit var topBar: LinearLayout
    private lateinit var suggestBox: LinearLayout
    private lateinit var catScroll: HorizontalScrollView
    private lateinit var searchInput: EditText
    private lateinit var statusTxt: TextView
    private lateinit var playerCard: LinearLayout
    private lateinit var playerView: PlayerView
    private lateinit var playingTitle: TextView
    private lateinit var qualBtn: TextView
    private lateinit var zoomBtn: TextView
    private lateinit var fullBtn: TextView
    private lateinit var listScroll: ScrollView
    private lateinit var listBox: LinearLayout
    private lateinit var loadMoreBtn: TextView
    private var curVidUrl: String = ""
    private var curVidTitle: String = ""
    private var pendingResumeMs: Long = 0L
    private val histTicker = object : Runnable {
        override fun run() {
            try {
                val p = exoPlayer
                if (p != null && p.isPlaying && curVidUrl.isNotEmpty()) {
                    val pos = p.currentPosition
                    if (pos > 2000L) saveHistoryItem(curVidUrl, curVidTitle, pos)
                }
            } catch (_: Exception) {}
            ui.postDelayed(this, 4000L)
        }
    }
    @Volatile private var suggestSeq = 0
    @Volatile private var suppressSuggestUntil = 0L
    @Volatile private var isLoadingMore = false
    private var isMiniMode = false
    private var origUseController = true
    private lateinit var rootRef: ViewGroup
    private lateinit var miniPopup: LinearLayout
    private lateinit var miniVideoSlot: FrameLayout
    private lateinit var miniPlayBtn: TextView
    private var savedPlayerLp: ViewGroup.LayoutParams? = null
    private var pDownX = 0f
    private var pDownY = 0f
    private var pTracking = false
    private var miniDragX = 0f
    private var miniDragY = 0f
    private var miniStartTx = 0f
    private var miniStartTy = 0f
    private var miniMoved = false
    private lateinit var devBadge: TextView

    private var preferHd = false
    private var zoomMode = 0 // 0=FIT, 1=ZOOM, 2=FILL
    private var pinchScale = 1.0f
    private var isFullscreen = false
    private var currentVideoUrl = ""
    private var currentVideoTitle = ""
    private var activeExtractor: SearchExtractor? = null
    private var nextPage: Page? = null
    private var suggestRunnable: Runnable? = null

    private fun dp(v: Int): Int = Math.round(v * resources.displayMetrics.density)
    private fun pill(bg: Int, stroke: Int, rad: Int): GradientDrawable = GradientDrawable().apply {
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
        buildUi()
        initExoPlayer()
        loadSearch("Trending India latest videos")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        try {
            if (!isFullscreen && playerCard.visibility == View.VISIBLE) {
                val screenW = resources.displayMetrics.widthPixels
                playerView.layoutParams = LinearLayout.LayoutParams(-1, (screenW * 9) / 16)
            }
        } catch (_: Throwable) {}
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

    private fun initExoPlayer() {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(10000, 30000, 1500, 3000)
            .build()
        val dataSourceFactory = OkHttpDataSource.Factory(okHttp)
            .setUserAgent("Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        exoPlayer = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && pendingResumeMs > 3000L) {
                    val seekTarget = pendingResumeMs
                    pendingResumeMs = 0L
                    exoPlayer?.seekTo(seekTarget)
                }
                        when (state) {
                            Player.STATE_BUFFERING -> statusTxt.text = "● Buffering..."
                            Player.STATE_READY -> statusTxt.text = "● Playing (${if (preferHd) "720p HD" else "360p Smooth"})"
                            Player.STATE_ENDED -> statusTxt.text = "● Video finished"
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        statusTxt.text = "✗ Playback error: ${error.errorCodeName}"
                    }
                })
            }
        playerView.player = exoPlayer
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // YouTube Header
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        val ytIcon = TextView(this).apply {
            text = "▶"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = pill(0xFFFF0000.toInt(), 0, 7)
            setPadding(dp(9), dp(3), dp(9), dp(3))
        }
        val ytTitle = TextView(this).apply {
            text = "YouTube"
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), 0, dp(10), 0)
        }
        topBar.addView(ytIcon)
        topBar.addView(ytTitle)

        searchInput = EditText(this).apply {
            hint = "Search YouTube"
            setHintTextColor(0xFF888888.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = pill(0xFF181818.toInt(), 0xFF2C2C2C.toInt(), 20)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    val q = text.toString().trim()
                    if (q.isNotEmpty()) runSearchAndHideKb(q)
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim() ?: ""
                    suggestRunnable?.let { ui.removeCallbacks(it) }
                    if (q.isEmpty()) {
                        suggestBox.visibility = View.GONE
                        suggestBox.removeAllViews()
                        return
                    }
                    val r = Runnable { fetchSuggestions(q) }
                    suggestRunnable = r
                    ui.postDelayed(r, 250)
                }
            })
        }
        topBar.addView(searchInput, LinearLayout.LayoutParams(0, -2, 1f))
        val micBtn = TextView(this).apply {
            text = "🎤"
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { startVoiceSearch() }
        }
        topBar.addView(micBtn, LinearLayout.LayoutParams(-2, -2))

        val goBtn = TextView(this).apply {
            text = "🔍"
            setTextColor(Color.WHITE)
            textSize = 15f
            background = pill(0xFF222222.toInt(), 0, 20)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                val q = searchInput.text.toString().trim()
                if (q.isNotEmpty()) runSearchAndHideKb(q)
            }
        }
        topBar.addView(goBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        root.addView(topBar)

        // Live Search Suggestions Box
        suggestBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF121212.toInt())
            visibility = View.GONE
        }
        root.addView(suggestBox, LinearLayout.LayoutParams(-1, -2))

        // Category Chips
        catScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), dp(2), dp(12), dp(8))
        }
        val catRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cats = listOf(
            "All" to "Trending India latest videos",
            "Movies" to "Hindi dubbed full movie",
            "Music" to "Hindi new songs",
            "Tech" to "Android tech tips Hindi",
            "Gaming" to "Free Fire Max gameplay",
            "Comedy" to "Hindi comedy videos"
        )
        for ((idx, pair) in cats.withIndex()) {
            val chip = TextView(this).apply {
                text = pair.first
                setTextColor(if (idx == 0) Color.BLACK else Color.WHITE)
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                background = pill(if (idx == 0) Color.WHITE else 0xFF222222.toInt(), 0, 10)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener {
                    searchInput.setText("")
                    suggestBox.visibility = View.GONE
                    loadSearch(pair.second)
                }
            }
            catRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        val histChip = TextView(this).apply {
            text = "History"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#242A36"))
                setStroke(dp(1), Color.parseColor("#5500E5FF"))
                cornerRadius = dp(18).toFloat()
            }
            setOnClickListener { showHistoryDialog() }
        }
        catRow.addView(histChip, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(6), 0, dp(6), 0) })
        catScroll.addView(catRow)
        root.addView(catScroll)

        // ExoPlayer Container (TextureView + Pinch-to-Zoom)
        playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        val screenW = resources.displayMetrics.widthPixels
        val playerH = (screenW * 9) / 16
        playerView = LayoutInflater.from(this).inflate(R.layout.player_view, null) as PlayerView

        // Pinch-to-Zoom Gesture (1.0x to 2.5x)
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                pinchScale = (pinchScale * detector.scaleFactor).coerceIn(1.0f, 2.5f)
                playerView.videoSurfaceView?.apply {
                    scaleX = pinchScale
                    scaleY = pinchScale
                }
                zoomBtn.text = "🔍 ${String.format("%.1fx", pinchScale)}"
                return true
            }
        })
        playerView.setOnTouchListener { _, event ->
            if (event.pointerCount > 1) {
                scaleDetector.onTouchEvent(event)
                true
            } else {
                scaleDetector.onTouchEvent(event)
                false
            }
        }
        playerCard.addView(playerView, LinearLayout.LayoutParams(-1, playerH))

        // Player Controls Bar
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF0E0E0E.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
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
            setTextColor(Color.WHITE)
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = pill(0xFF242424.toInt(), 0, 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                preferHd = !preferHd
                text = if (preferHd) "720p" else "360p"
                if (currentVideoUrl.isNotEmpty()) playVideo(currentVideoUrl, currentVideoTitle)
            }
        }
        ctrlRow.addView(qualBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })

        zoomBtn = TextView(this).apply {
            text = "🔍 FIT"
            setTextColor(Color.WHITE)
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = pill(0xFF242424.toInt(), 0, 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                pinchScale = 1.0f
                playerView.videoSurfaceView?.apply { scaleX = 1.0f; scaleY = 1.0f }
                zoomMode = (zoomMode + 1) % 3
                when (zoomMode) {
                    0 -> {
                        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        text = "🔍 FIT"
                    }
                    1 -> {
                        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        text = "🔍 ZOOM"
                    }
                    else -> {
                        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                        text = "🔍 FULL"
                    }
                }
            }
        }
        ctrlRow.addView(zoomBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })

        fullBtn = TextView(this).apply {
            text = "⛶ FULL"
            setTextColor(Color.BLACK)
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = pill(0xFF00E5FF.toInt(), 0, 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { toggleFullscreen() }
        }
        ctrlRow.addView(fullBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            background = pill(0xFFFF0000.toInt(), 0, 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                if (isFullscreen) toggleFullscreen()
                exoPlayer?.stop()
                playerCard.visibility = View.GONE
            }
        }
        ctrlRow.addView(closeBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
        playerCard.addView(ctrlRow)
        root.addView(playerCard)

        statusTxt = TextView(this).apply {
            text = "● Loading YouTube..."
            setTextColor(0xFFAAAAAA.toInt())
            textSize = 11f
            setPadding(dp(12), dp(4), dp(12), dp(6))
        }
        root.addView(statusTxt)

        listScroll = ScrollView(this)
        val innerWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        loadMoreBtn = TextView(this).apply {
            text = ""; visibility = View.GONE
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = pill(0xFF222222.toInt(), 0xFF333333.toInt(), 20)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.GONE
            setOnClickListener { loadNextPage() }
        }
        innerWrap.addView(listBox)
        innerWrap.addView(loadMoreBtn, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(6); bottomMargin = dp(16)
        })
        listScroll.addView(innerWrap)
        root.addView(listScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        devBadge = TextView(this).apply {
            text = "◈  Crafted by Bipin Kumar"
            setTextColor(0xFF888888.toInt())
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        root.addView(devBadge, LinearLayout.LayoutParams(-1, -2))

        rootRef = root
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        root.requestFocus()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)

        loadMoreBtn.visibility = View.GONE
        loadMoreBtn.text = ""
        listScroll.viewTreeObserver.addOnScrollChangedListener {
            if (!isLoadingMore && Page.isValid(nextPage) && listScroll.childCount > 0) {
                val child = listScroll.getChildAt(0)
                val diff = child.bottom - (listScroll.height + listScroll.scrollY)
                if (diff <= dp(320)) loadNextPage()
            }
        }

        miniVideoSlot = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        miniPlayBtn = TextView(this).apply {
            text = "⏸"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                exoPlayer?.let { p ->
                    if (p.isPlaying) { p.playWhenReady = false; text = "▶" }
                    else { p.playWhenReady = true; text = "⏸" }
                }
            }
        }
        val miniExpandBtn = TextView(this).apply {
            text = "⤢"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { setMiniMode(false) }
        }
        val miniCloseBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { closeMiniPlayer() }
        }
        val miniBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#141820"))
            addView(miniPlayBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(miniExpandBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(miniCloseBtn, LinearLayout.LayoutParams(0, -2, 1f))
        }
        miniPopup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            elevation = dp(12).toFloat()
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#141820"))
                setStroke(dp(1), Color.parseColor("#4400E5FF"))
                cornerRadius = dp(10).toFloat()
            }
            addView(miniVideoSlot, LinearLayout.LayoutParams(-1, dp(124)))
            addView(miniBar, LinearLayout.LayoutParams(-1, -2))
        }
        val overlayRoot = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(root, FrameLayout.LayoutParams(-1, -1))
            addView(miniPopup, FrameLayout.LayoutParams(dp(224), -2, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(12), dp(12), dp(12), dp(18))
            })
        }
        setContentView(overlayRoot)
        ui.postDelayed(histTicker, 4000L)
        ui.post { currentFocus?.clearFocus(); rootRef.requestFocus() }
    }

    
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::playerCard.isInitialized && playerCard.visibility == View.VISIBLE && !isFullscreen && !isMiniMode) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val r = Rect()
                    playerCard.getGlobalVisibleRect(r)
                    if (r.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                        pDownX = ev.rawX
                        pDownY = ev.rawY
                        pTracking = true
                    } else {
                        pTracking = false
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pTracking) {
                        val dy = ev.rawY - pDownY
                        val dx = kotlin.math.abs(ev.rawX - pDownX)
                        if (dy > dp(45) && dy > dx * 1.2f) {
                            pTracking = false
                            setMiniMode(true)
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pTracking = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setMiniMode(enable: Boolean) {
        if (enable) {
            if (isMiniMode || isFullscreen || playerCard.visibility != View.VISIBLE) return
            isMiniMode = true
            savedPlayerLp = playerView.layoutParams
            origUseController = playerView.useController
            (playerView.parent as? ViewGroup)?.removeView(playerView)
            playerCard.visibility = View.GONE
            playerView.useController = false
            playerView.hideController()
            miniVideoSlot.removeAllViews()
            miniVideoSlot.addView(playerView, FrameLayout.LayoutParams(-1, -1))
            val touchOverlay = View(this).apply {
                setBackgroundColor(Color.TRANSPARENT)
                setOnTouchListener { _, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            miniDragX = e.rawX
                            miniDragY = e.rawY
                            miniStartTx = miniPopup.translationX
                            miniStartTy = miniPopup.translationY
                            miniMoved = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = e.rawX - miniDragX
                            val dy = e.rawY - miniDragY
                            if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) miniMoved = true
                            miniPopup.translationX = miniStartTx + dx
                            miniPopup.translationY = miniStartTy + dy
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!miniMoved) setMiniMode(false)
                            true
                        }
                        else -> false
                    }
                }
            }
            miniVideoSlot.addView(touchOverlay, FrameLayout.LayoutParams(-1, -1))
            miniPopup.translationX = 0f
            miniPopup.translationY = 0f
            miniPlayBtn.text = if (exoPlayer?.isPlaying == true) "⏸" else "▶"
            miniPopup.visibility = View.VISIBLE
            playerView.player = null
            playerView.player = exoPlayer
        } else {
            if (!isMiniMode) return
            isMiniMode = false
            miniPopup.visibility = View.GONE
            (playerView.parent as? ViewGroup)?.removeView(playerView)
            miniVideoSlot.removeAllViews()
            playerView.useController = origUseController
            playerCard.addView(playerView, 0, savedPlayerLp ?: LinearLayout.LayoutParams(-1, dp(220)))
            playerCard.visibility = View.VISIBLE
            playerView.player = null
            playerView.player = exoPlayer
        }
    }

    private fun closeMiniPlayer() {
        if (isMiniMode) {
            isMiniMode = false
            miniPopup.visibility = View.GONE
            (playerView.parent as? ViewGroup)?.removeView(playerView)
            miniVideoSlot.removeAllViews()
            playerView.useController = origUseController
            playerCard.addView(playerView, 0, savedPlayerLp ?: LinearLayout.LayoutParams(-1, dp(220)))
        }
        exoPlayer?.playWhenReady = false
        exoPlayer?.stop()
        playerCard.visibility = View.GONE
    }

private fun runSearchAndHideKb(query: String) {
        suppressSuggestUntil = System.currentTimeMillis() + 900L
        suggestSeq++
        suggestRunnable?.let { ui.removeCallbacks(it) }
        currentFocus?.clearFocus()
        if (::rootRef.isInitialized) rootRef.requestFocus()
        ui.post {
            suggestSeq++
            suggestRunnable?.let { ui.removeCallbacks(it) }
            suggestBox.visibility = View.GONE
            suggestBox.removeAllViews()
        }
        suggestBox.visibility = View.GONE
        suggestBox.removeAllViews()
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
        } catch (_: Throwable) {}
        loadSearch(query)
    }

    private fun fetchSuggestions(query: String) {
        if (System.currentTimeMillis() < suppressSuggestUntil) return
        val mySeq = ++suggestSeq
        Thread {
            try {
                val url = "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=${URLEncoder.encode(query, "UTF-8")}"
                okHttp.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { resp ->
                    val body = resp.body?.string() ?: return@use
                    val arr = JSONArray(body).optJSONArray(1) ?: return@use
                    val list = mutableListOf<String>()
                    for (i in 0 until minOf(arr.length(), 6)) {
                        list.add(arr.getString(i))
                    }
                    ui.post {
                        if (searchInput.text.toString().trim() != query) return@post
                        suggestBox.removeAllViews()
                        if (list.isEmpty()) {
                            suggestBox.visibility = View.GONE
                            return@post
                        }
                        for (item in list) {
                            val row = TextView(this).apply {
                                text = "🔍  $item"
                                setTextColor(Color.WHITE)
                                textSize = 14f
                                setPadding(dp(16), dp(10), dp(16), dp(10))
                                setOnClickListener {
                                    searchInput.setText(item)
                                    searchInput.setSelection(item.length)
                                    runSearchAndHideKb(item)
                                }
                            }
                            suggestBox.addView(row)
                        }
                        if (mySeq == suggestSeq && System.currentTimeMillis() >= suppressSuggestUntil) { suggestBox.visibility = View.VISIBLE } else { suggestBox.removeAllViews(); suggestBox.visibility = View.GONE }
                    }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private fun toggleFullscreen() {
        try {
            isFullscreen = !isFullscreen
            if (isFullscreen) {
                suggestBox.visibility = View.GONE
                topBar.visibility = View.GONE
                catScroll.visibility = View.GONE
                listScroll.visibility = View.GONE
                statusTxt.visibility = View.GONE
                devBadge.visibility = View.GONE
                playerCard.layoutParams = LinearLayout.LayoutParams(-1, -1)
                playerView.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                fullBtn.text = "EXIT FULL"
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
            } else {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                topBar.visibility = View.VISIBLE
                catScroll.visibility = View.VISIBLE
                listScroll.visibility = View.VISIBLE
                statusTxt.visibility = View.VISIBLE
                devBadge.visibility = View.VISIBLE
                val screenW = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
                playerCard.layoutParams = LinearLayout.LayoutParams(-1, -2)
                playerView.layoutParams = LinearLayout.LayoutParams(-1, (screenW * 9) / 16)
                fullBtn.text = "⛶ FULL"
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
        } catch (e: Throwable) {
            statusTxt.text = "✗ Fullscreen err: ${e.message}"
        }
    }

    private fun loadSearch(query: String) {
        isLoadingMore = false
        suppressSuggestUntil = System.currentTimeMillis() + 900L
        suggestSeq++
        suggestRunnable?.let { ui.removeCallbacks(it) }
        suggestBox.visibility = View.GONE
        suggestBox.removeAllViews()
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
                        statusTxt.text = "● ${listBox.childCount} videos ready"
                        loadMoreBtn.visibility = if (Page.isValid(nextPage)) View.GONE else View.GONE
                        listScroll.scrollTo(0, 0)
                    }
                }
            } catch (e: Throwable) {
                ui.post { statusTxt.text = "✗ Search error: ${e.message?.take(60)}" }
            }
        }.start()
    }

    private fun loadNextPage() {
        val ext = activeExtractor ?: return
        val np = nextPage ?: return
        if (isLoadingMore) return
        isLoadingMore = true
        loadMoreBtn.visibility = View.GONE
        Thread {
            try {
                val page = ext.getPage(np)
                nextPage = page.nextPage
                val items = page.items.filterIsInstance<StreamInfoItem>().map { toVideoItem(it) }
                ui.post {
                    for (v in items) addVideoCard(v)
                    statusTxt.text = "● ${listBox.childCount} videos loaded"
                    isLoadingMore = false; loadMoreBtn.visibility = View.GONE
                    loadMoreBtn.visibility = if (Page.isValid(nextPage)) View.GONE else View.GONE
                }
            } catch (_: Throwable) {
                isLoadingMore = false; ui.post { loadMoreBtn.visibility = View.GONE }
            }
        }.start()
    }

    private fun toVideoItem(it: StreamInfoItem): VideoItem {
        val thumb = it.thumbnails.lastOrNull()?.url ?: ""
        return VideoItem(it.url, it.name ?: "Video", it.uploaderName ?: "YouTube", thumb, formatSec(it.duration), it.viewCount)
    }

    private fun addVideoCard(v: VideoItem) {
        val cardView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(0, 0, 0, dp(16))
            setOnClickListener { if (isMiniMode) setMiniMode(false); playVideo(v.url, v.title) }
        }
        val screenW = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val thumbH = (screenW * 9) / 16
        val thumbWrap = FrameLayout(this)
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            setBackgroundColor(0xFF121212.toInt())
        }
        thumbWrap.addView(iv, FrameLayout.LayoutParams(-1, thumbH))
        if (v.duration.isNotEmpty()) {
            val durBadge = TextView(this).apply {
                text = v.duration
                setTextColor(Color.WHITE)
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                background = pill(0xCC000000.toInt(), 0, 4)
                setPadding(dp(6), dp(2), dp(6), dp(2))
            }
            thumbWrap.addView(durBadge, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(10)
                bottomMargin = dp(8)
            })
        }
        cardView.addView(thumbWrap, LinearLayout.LayoutParams(-1, thumbH))
        loadThumb(v.thumb, iv)

        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(12), dp(10), dp(12), 0)
        }
        val avatarColors = intArrayOf(0xFFE53935.toInt(), 0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFF8E24AA.toInt(), 0xFFFB8C00.toInt())
        val avColor = avatarColors[Math.abs(v.author.hashCode()) % avatarColors.size]
        val avatar = TextView(this).apply {
            text = v.author.firstOrNull()?.uppercase() ?: "Y"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = pill(avColor, 0, 20)
        }
        metaRow.addView(avatar, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(12) })

        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val t = TextView(this).apply {
            text = v.title
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
        }
        val viewsStr = if (v.views > 0) "  •  ${formatViews(v.views)}" else ""
        val sub = TextView(this).apply {
            text = "${v.author}$viewsStr"
            setTextColor(0xFFAAAAAA.toInt())
            textSize = 12f
            maxLines = 1
        }
        textCol.addView(t)
        textCol.addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        metaRow.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
        cardView.addView(metaRow)
        listBox.addView(cardView)
    }

    private fun loadThumb(url: String, iv: ImageView) {
        if (url.isEmpty()) return
        thumbCache[url]?.let { iv.setImageBitmap(it); return }
        Thread {
            try {
                okHttp.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { resp ->
                    val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                    val bmp = BitmapFactory.decodeStream(resp.body?.byteStream(), null, opts)
                    if (bmp != null) {
                        synchronized(thumbCache) {
                            if (thumbCache.size > 16) thumbCache.remove(thumbCache.keys.first())
                            thumbCache[url] = bmp
                        }
                        ui.post { iv.setImageBitmap(bmp) }
                    }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private fun playVideo(videoUrl: String, title: String) {
        try {
            val p = exoPlayer
            if (p != null && curVidUrl.isNotEmpty() && p.currentPosition > 2000L) {
                saveHistoryItem(curVidUrl, curVidTitle, p.currentPosition)
            }
        } catch (_: Exception) {}
        curVidUrl = videoUrl
        curVidTitle = title
        pendingResumeMs = getSavedPos(videoUrl)
        saveHistoryItem(videoUrl, title, pendingResumeMs)
        currentVideoUrl = videoUrl
        currentVideoTitle = title
        suggestBox.visibility = View.GONE
        playerCard.visibility = View.VISIBLE
        playingTitle.text = title
        statusTxt.text = "● Loading stream..."
        exoPlayer?.stop()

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
                    exoPlayer?.setMediaItem(MediaItem.fromUri(streamUrl))
                    exoPlayer?.prepare()
                    exoPlayer?.playWhenReady = true
                }
            } catch (e: Throwable) {
                ui.post { statusTxt.text = "✗ Error: ${e.message?.take(70)}" }
            }
        }.start()
    }

    private fun formatViews(v: Long): String = when {
        v >= 1_000_000 -> String.format("%.1fM views", v / 1_000_000.0)
        v >= 1_000 -> String.format("%.1fK views", v / 1_000.0)
        else -> "$v views"
    }

    private fun formatSec(sec: Long): String {
        if (sec <= 0) return ""
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    override fun onPause() {
        super.onPause()
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        exoPlayer?.release()
        exoPlayer = null
    }

    override fun onBackPressed() {
        if (suggestBox.visibility == View.VISIBLE) {
            suggestBox.visibility = View.GONE
        } else if (isFullscreen) {
            toggleFullscreen()
        } else if (playerCard.visibility == View.VISIBLE) {
            exoPlayer?.stop()
            playerCard.visibility = View.GONE
        } else {
            super.onBackPressed()
        }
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

    private fun startVoiceSearch() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Bolo kya dekhna hai...")
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, 9001)
        } catch (_: Exception) {
            Toast.makeText(this, "Voice search is device par available nahi hai", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 9001 && resultCode == RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()?.let { toHinglish(it) }
            if (!spoken.isNullOrEmpty()) {
                searchInput.setText(spoken)
                runSearchAndHideKb(spoken)
            }
        }
    }

    private fun histPrefs() = getSharedPreferences("pt_hist_v1", Context.MODE_PRIVATE)

    private fun loadHistoryArray(): JSONArray {
        return try { JSONArray(histPrefs().getString("items", "[]")) } catch (_: Exception) { JSONArray() }
    }

    private fun saveHistoryItem(url: String, title: String, pos: Long) {
        if (url.isBlank()) return
        try {
            val oldArr = loadHistoryArray()
            val newArr = JSONArray()
            val obj = JSONObject().apply {
                put("url", url)
                put("title", title)
                put("pos", pos)
            }
            newArr.put(obj)
            for (i in 0 until oldArr.length()) {
                val it = oldArr.optJSONObject(i) ?: continue
                if (it.optString("url") != url) newArr.put(it)
                if (newArr.length() >= 50) break
            }
            histPrefs().edit().putString("items", newArr.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun getSavedPos(url: String): Long {
        val arr = loadHistoryArray()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            if (it.optString("url") == url) return it.optLong("pos", 0L)
        }
        return 0L
    }

    private fun fmtTime(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s2 = sec % 60L
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s2) else String.format("%02d:%02d", m, s2)
    }

    private fun showHistoryDialog() {
        val arr = loadHistoryArray()
        if (arr.length() == 0) {
            Toast.makeText(this, "Abhi koi watch history nahi hai", Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1016"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        var dlg: AlertDialog? = null
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val u = it.optString("url")
            val t = it.optString("title")
            val pos = it.optLong("pos", 0L)
            val row = TextView(this).apply {
                text = if (pos > 3000L) "▶ $t\n   Resume: ${fmtTime(pos)}" else "▶ $t"
                setTextColor(Color.WHITE)
                textSize = 14f
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#181D26"))
                    cornerRadius = dp(8).toFloat()
                }
                setOnClickListener {
                    dlg?.dismiss()
                    if (isMiniMode) setMiniMode(false)
                    playVideo(u, t)
                }
            }
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(8)) })
        }
        val sc = ScrollView(this).apply { addView(box) }
        dlg = AlertDialog.Builder(this)
            .setTitle("Watch History")
            .setView(sc)
            .setNegativeButton("Close", null)
            .setNeutralButton("Clear All") { _, _ ->
                histPrefs().edit().remove("items").apply()
                Toast.makeText(this, "History clear ho gayi", Toast.LENGTH_SHORT).show()
            }
            .create()
        dlg.show()
    }


    private fun toHinglish(input: String): String {
        val clean = input.replace("\u093C", "")
        if (clean.none { it in '\u0900'..'\u097F' }) return clean
        val cons = mapOf(
            'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
            'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
            'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
            'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
            'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
            'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v", 'श' to "sh",
            'ष' to "sh", 'स' to "s", 'ह' to "h", 'ळ' to "l"
        )
        val vowels = mapOf(
            'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee", 'उ' to "u",
            'ऊ' to "oo", 'ऋ' to "ri", 'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au"
        )
        val matras = mapOf(
            'ा' to "a", 'ि' to "i", 'ी' to "ee", 'ु' to "u", 'ू' to "oo",
            'ृ' to "ri", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au",
            'ॉ' to "o", 'ॅ' to "e"
        )
        val sb = StringBuilder()
        var i = 0
        while (i < clean.length) {
            val ch = clean[i]
            val next = if (i + 1 < clean.length) clean[i + 1] else ' '
            when {
                ch in cons -> {
                    sb.append(cons[ch])
                    if (next == '्') {
                        i++
                    } else if (next in matras) {
                        sb.append(matras[next])
                        i++
                    } else if (next in '\u0900'..'\u097F' && next != 'ं' && next != 'ँ') {
                        sb.append('a')
                    }
                }
                ch in vowels -> sb.append(vowels[ch])
                ch in matras -> sb.append(matras[ch])
                ch == 'ं' || ch == 'ँ' -> sb.append('n')
                ch == 'ः' -> sb.append('h')
                ch == '्' -> {}
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

}
