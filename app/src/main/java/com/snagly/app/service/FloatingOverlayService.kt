package com.snagly.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.NotificationCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.request.ImageRequest
import com.snagly.app.R
import com.snagly.app.SnaglyApplication
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.DownloadStatus
import com.snagly.app.domain.FetchedVideoInfo
import com.snagly.app.domain.TrimRange
import com.snagly.app.domain.VideoQualityOption
import com.snagly.app.ui.MainActivity
import com.snagly.app.util.PermissionsHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * ForegroundService rendering a draggable floating circle bubble on top of other apps.
 * Tapping expands the Floating Tab and automatically checks the clipboard (or shared intent URL)
 * to pre-fill and run background HLS/DASH/MP4 stream & resolution detection.
 *
 * AdMob Policy Note: Zero AdMob views are placed inside this WindowManager overlay.
 */
class FloatingOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: View
    private lateinit var floatingTabView: View
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var tabParams: WindowManager.LayoutParams
    private lateinit var queueAdapter: OverlayQueueAdapter
    private lateinit var imageLoader: ImageLoader

    private lateinit var etUrl: EditText
    private lateinit var btnFetch: Button
    private lateinit var tvError: TextView
    private lateinit var pbFetching: ProgressBar
    private lateinit var tvFetchingStatus: TextView
    private lateinit var layoutFetched: LinearLayout
    private lateinit var ivThumb: ImageView
    private lateinit var tvTitle: TextView
    private lateinit var tvMeta: TextView
    private lateinit var switchTrim: SwitchCompat
    private lateinit var layoutTrimInputs: LinearLayout
    private lateinit var etTrimStart: EditText
    private lateinit var etTrimEnd: EditText
    private lateinit var layoutChips: LinearLayout

    private var isExpanded = false
    private var currentVideo: FetchedVideoInfo? = null
    private var detectJob: Job? = null
    private var lastAutoDetectedUrl: String? = null

    private val app get() = application as SnaglyApplication

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        imageLoader = ImageLoader(this)
        startForegroundCompat(createNotification())
        setupOverlayViews()
        observeQueue()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_EXPAND -> if (!isExpanded) expandToFloatingTab(autoDetectClipboard = true)
            ACTION_COLLAPSE -> if (isExpanded) collapseToBubble()
            ACTION_FETCH_URL -> {
                val url = PermissionsHelper.extractFirstHttpUrl(intent.getStringExtra(EXTRA_URL))
                if (!isExpanded) expandToFloatingTab(autoDetectClipboard = false)
                if (!url.isNullOrBlank()) {
                    etUrl.setText(url)
                    etUrl.setSelection(url.length)
                    lastAutoDetectedUrl = url
                    triggerBackgroundDetect(url)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        detectJob?.cancel()
        serviceScope.cancel()
        runCatching { if (::bubbleView.isInitialized && bubbleView.isAttachedToWindow) windowManager.removeView(bubbleView) }
        runCatching { if (::floatingTabView.isInitialized && floatingTabView.isAttachedToWindow) windowManager.removeView(floatingTabView) }
        isServiceRunning = false
    }

    private fun startForegroundCompat(notification: Notification) {
        isServiceRunning = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, SnaglyApplication.CHANNEL_OVERLAY)
            .setSmallIcon(R.drawable.ic_snagly_mark)
            .setContentTitle(getString(R.string.overlay_notif_title))
            .setContentText(getString(R.string.overlay_notif_text))
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop Bubble", stopIntent)
            .setOngoing(true)
            .build()
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun setupOverlayViews() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val themedContext = ContextThemeWrapper(this, R.style.Theme_Snagly)
        val inflater = LayoutInflater.from(themedContext)
        bubbleView = inflater.inflate(R.layout.layout_floating_bubble, null)
        floatingTabView = inflater.inflate(R.layout.layout_floating_tab, null)

        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 280
        }

        tabParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 120
        }

        attachBubbleDragListener()
        bindFloatingTabUi()

        windowManager.addView(bubbleView, bubbleParams)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachBubbleDragListener() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = bubbleParams.x
                    initialY = bubbleParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        moved = true
                    }
                    bubbleParams.x = initialX + dx
                    bubbleParams.y = initialY + dy
                    if (bubbleView.isAttachedToWindow) {
                        windowManager.updateViewLayout(bubbleView, bubbleParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expandToFloatingTab(autoDetectClipboard = true)
                    } else {
                        snapBubbleToEdge()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapBubbleToEdge() {
        val screenWidth = resources.displayMetrics.widthPixels
        val targetX = if (bubbleParams.x + bubbleView.width / 2 < screenWidth / 2) {
            20
        } else {
            screenWidth - bubbleView.width - 20
        }
        bubbleParams.x = targetX
        if (bubbleView.isAttachedToWindow) {
            windowManager.updateViewLayout(bubbleView, bubbleParams)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindFloatingTabUi() {
        val headerHandle = floatingTabView.findViewById<LinearLayout>(R.id.headerDragHandle)
        val btnMinimize = floatingTabView.findViewById<TextView>(R.id.btnMinimizeBubble)
        val btnStop = floatingTabView.findViewById<TextView>(R.id.btnStopService)
        etUrl = floatingTabView.findViewById(R.id.etVideoUrl)
        val btnPaste = floatingTabView.findViewById<Button>(R.id.btnPasteUrl)
        btnFetch = floatingTabView.findViewById(R.id.btnFetchVideo)
        tvError = floatingTabView.findViewById(R.id.tvOverlayError)
        pbFetching = floatingTabView.findViewById(R.id.pbFetching)
        tvFetchingStatus = floatingTabView.findViewById(R.id.tvFetchingStatus)
        layoutFetched = floatingTabView.findViewById(R.id.layoutFetchedSection)
        ivThumb = floatingTabView.findViewById(R.id.ivVideoThumb)
        tvTitle = floatingTabView.findViewById(R.id.tvVideoTitle)
        tvMeta = floatingTabView.findViewById(R.id.tvVideoMeta)
        switchTrim = floatingTabView.findViewById(R.id.switchQuickTrim)
        layoutTrimInputs = floatingTabView.findViewById(R.id.layoutTrimInputs)
        etTrimStart = floatingTabView.findViewById(R.id.etTrimStart)
        etTrimEnd = floatingTabView.findViewById(R.id.etTrimEnd)
        layoutChips = floatingTabView.findViewById(R.id.layoutResolutionChips)
        val rvQueue = floatingTabView.findViewById<RecyclerView>(R.id.rvOverlayQueue)

        btnMinimize.setOnClickListener { collapseToBubble() }
        btnStop.setOnClickListener { stopSelf() }

        // Allow dragging the expanded Floating Tab by its header bar
        var tabStartX = 0
        var tabStartY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        headerHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    tabStartX = tabParams.x
                    tabStartY = tabParams.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tabParams.x = tabStartX + (event.rawX - touchStartX).toInt()
                    tabParams.y = (tabStartY + (event.rawY - touchStartY).toInt()).coerceAtLeast(24)
                    if (floatingTabView.isAttachedToWindow) {
                        windowManager.updateViewLayout(floatingTabView, tabParams)
                    }
                    true
                }
                else -> false
            }
        }

        // Dismiss soft keyboard cleanly when user taps outside the Floating Tab
        floatingTabView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                hideSoftKeyboard()
                etUrl.clearFocus()
                etTrimStart.clearFocus()
                etTrimEnd.clearFocus()
            }
            false
        }

        val focusEnabler = View.OnFocusChangeListener { v, hasFocus ->
            if (hasFocus && isExpanded) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        etUrl.onFocusChangeListener = focusEnabler
        etTrimStart.onFocusChangeListener = focusEnabler
        etTrimEnd.onFocusChangeListener = focusEnabler

        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                hideSoftKeyboard()
                triggerBackgroundDetect(etUrl.text.toString().trim())
                true
            } else {
                false
            }
        }

        switchTrim.setOnCheckedChangeListener { _, checked ->
            layoutTrimInputs.visibility = if (checked) View.VISIBLE else View.GONE
        }

        btnPaste.setOnClickListener {
            val clipUrl = readClipboardUrl(rawFallback = true)
            if (!clipUrl.isNullOrBlank()) {
                etUrl.setText(clipUrl)
                etUrl.setSelection(clipUrl.length)
                tvError.visibility = View.GONE
                triggerBackgroundDetect(clipUrl)
            } else {
                tvError.text = "Clipboard is empty."
                tvError.visibility = View.VISIBLE
            }
        }

        btnFetch.setOnClickListener {
            hideSoftKeyboard()
            triggerBackgroundDetect(etUrl.text.toString().trim())
        }

        queueAdapter = OverlayQueueAdapter(
            onPauseResume = { item ->
                serviceScope.launch {
                    if (item.status == DownloadStatus.PAUSED.name || item.status == DownloadStatus.FAILED.name) {
                        app.repository.resumeDownload(item.id)
                    } else {
                        app.repository.pauseDownload(item.id)
                    }
                }
            },
            onCancel = { item ->
                serviceScope.launch { app.repository.cancelDownload(item.id) }
            }
        )
        rvQueue.layoutManager = LinearLayoutManager(this)
        rvQueue.adapter = queueAdapter
    }

    private fun readClipboardUrl(rawFallback: Boolean = false): String? {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clipText = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (clipText.isEmpty()) return null
        return PermissionsHelper.extractFirstHttpUrl(clipText) ?: if (rawFallback) clipText else null
    }

    private fun tryAutoFillFromClipboard() {
        serviceScope.launch {
            // Brief yield so WindowManager window receives foreground focus for Android 10+ clipboard access
            delay(140L)
            if (!isExpanded) return@launch
            val clipUrl = readClipboardUrl(rawFallback = false) ?: return@launch
            val existing = etUrl.text.toString().trim()
            if (clipUrl != existing && (existing.isEmpty() || clipUrl != lastAutoDetectedUrl)) {
                val safety = BlockedSites.evaluate(clipUrl)
                if (!safety.blocked) {
                    etUrl.setText(clipUrl)
                    etUrl.setSelection(clipUrl.length)
                    lastAutoDetectedUrl = clipUrl
                    triggerBackgroundDetect(clipUrl)
                }
            }
        }
    }

    private fun triggerBackgroundDetect(rawUrl: String) {
        val url = PermissionsHelper.extractFirstHttpUrl(rawUrl) ?: rawUrl.trim()
        val safety = BlockedSites.evaluate(url)
        if (safety.blocked) {
            layoutFetched.visibility = View.GONE
            tvError.text = safety.reason
            tvError.visibility = View.VISIBLE
            return
        }

        detectJob?.cancel()
        tvError.visibility = View.GONE
        pbFetching.visibility = View.VISIBLE
        tvFetchingStatus.visibility = View.VISIBLE
        tvFetchingStatus.text = "Detecting streams & resolutions in background..."
        btnFetch.isEnabled = false

        detectJob = serviceScope.launch {
            val result = runCatching {
                app.extractor.fetchMetadata(url) { stage ->
                    serviceScope.launch {
                        tvFetchingStatus.text = stage
                    }
                }
            }

            pbFetching.visibility = View.GONE
            tvFetchingStatus.visibility = View.GONE
            btnFetch.isEnabled = true

            result.onSuccess { info ->
                currentVideo = info
                layoutFetched.visibility = View.VISIBLE
                tvTitle.text = info.title
                tvMeta.text = buildString {
                    append(if (info.durationSec > 0) formatDuration(info.durationSec) else "Stream ready")
                    append(" · ${info.qualities.size} options")
                    if (info.isLive) append(" · LIVE")
                }
                if (info.durationSec > 0 && etTrimEnd.text.isNullOrBlank()) {
                    etTrimEnd.setText(formatDuration(info.durationSec))
                }
                if (!info.thumbnailUrl.isNullOrBlank()) {
                    val req = ImageRequest.Builder(this@FloatingOverlayService)
                        .data(info.thumbnailUrl)
                        .target(ivThumb)
                        .build()
                    imageLoader.enqueue(req)
                } else {
                    ivThumb.setImageResource(R.drawable.ic_snagly_mark)
                }

                renderResolutionChips(layoutChips, info.qualities) { chosen ->
                    val trimRange = if (switchTrim.isChecked) {
                        val s = parseTimestamp(etTrimStart.text.toString()) ?: 0L
                        val e = parseTimestamp(etTrimEnd.text.toString()) ?: (s + 30L)
                        if (e > s) TrimRange(s, e) else null
                    } else null

                    serviceScope.launch {
                        app.repository.enqueueDownload(
                            title = info.title,
                            sourceUrl = info.pageUrl,
                            thumbnailUrl = info.thumbnailUrl,
                            quality = chosen,
                            trimRange = trimRange
                        ).onFailure { err ->
                            tvError.text = err.message ?: "Unable to queue download."
                            tvError.visibility = View.VISIBLE
                        }
                    }
                }
            }.onFailure { err ->
                layoutFetched.visibility = View.GONE
                tvError.text = err.message ?: "Could not detect playable streams on this page."
                tvError.visibility = View.VISIBLE
            }
        }
    }

    private fun renderResolutionChips(
        container: LinearLayout,
        qualities: List<VideoQualityOption>,
        onChipClick: (VideoQualityOption) -> Unit
    ) {
        container.removeAllViews()
        qualities.forEach { option ->
            val chip = TextView(this).apply {
                text = option.label
                setTextColor(getColor(R.color.snagly_ink))
                textSize = 11.5f
                setBackgroundResource(R.drawable.bg_chip_selector)
                setPadding(28, 16, 28, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 12 }
                layoutParams = lp
                setOnClickListener {
                    isSelected = true
                    onChipClick(option)
                }
            }
            container.addView(chip)
        }
    }

    private fun observeQueue() {
        val tvBadge = bubbleView.findViewById<TextView>(R.id.tvBubbleBadge)
        val tvQueueCount = floatingTabView.findViewById<TextView>(R.id.tvQueueCount)
        val tvQueueEmpty = floatingTabView.findViewById<TextView>(R.id.tvQueueEmpty)
        val rvQueue = floatingTabView.findViewById<RecyclerView>(R.id.rvOverlayQueue)

        serviceScope.launch {
            app.repository.activeQueue.collectLatest { items ->
                queueAdapter.submitList(items)
                tvQueueCount.text = "${items.size} active"
                tvQueueEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                rvQueue.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE

                if (items.isNotEmpty()) {
                    tvBadge.text = items.size.toString()
                    tvBadge.visibility = View.VISIBLE
                } else {
                    tvBadge.visibility = View.GONE
                }
            }
        }
    }

    private fun expandToFloatingTab(autoDetectClipboard: Boolean) {
        if (!isExpanded) {
            isExpanded = true
            if (bubbleView.isAttachedToWindow) windowManager.removeView(bubbleView)
            if (!floatingTabView.isAttachedToWindow) windowManager.addView(floatingTabView, tabParams)
        }
        if (autoDetectClipboard) {
            tryAutoFillFromClipboard()
        }
    }

    private fun collapseToBubble() {
        if (!isExpanded) return
        isExpanded = false
        hideSoftKeyboard()
        if (floatingTabView.isAttachedToWindow) windowManager.removeView(floatingTabView)
        if (!bubbleView.isAttachedToWindow) windowManager.addView(bubbleView, bubbleParams)
    }

    private fun hideSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(floatingTabView.windowToken, 0)
    }

    private fun formatDuration(sec: Long): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun parseTimestamp(raw: String): Long? {
        val parts = raw.trim().split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            1 -> parts[0]
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    companion object {
        const val ACTION_START = "com.snagly.app.action.START_OVERLAY"
        const val ACTION_STOP = "com.snagly.app.action.STOP_OVERLAY"
        const val ACTION_EXPAND = "com.snagly.app.action.EXPAND_OVERLAY"
        const val ACTION_COLLAPSE = "com.snagly.app.action.COLLAPSE_OVERLAY"
        const val ACTION_FETCH_URL = "com.snagly.app.action.FETCH_URL_OVERLAY"
        const val EXTRA_URL = "extra_url"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isServiceRunning: Boolean = false
            private set
    }
}
