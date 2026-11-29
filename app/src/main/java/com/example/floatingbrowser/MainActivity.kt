package com.example.floatingbrowser

import android.app.*
import android.animation.ValueAnimator
import android.content.*
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.service.quicksettings.TileService
import android.service.quicksettings.Tile
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebViewClient
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min

class MainActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Settings.canDrawOverlays(this)) start() else
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }
    override fun onResume() {
        super.onResume()
        if (Settings.canDrawOverlays(this)) start()
    }
    private fun start() {
        startForegroundService(Intent(this, FloatingBrowserService::class.java))
        finish()
    }
}

class FloatingBrowserService : Service() {
    private companion object {
        const val BOOKMARKS_URL = "https://bookmarks.local/"
    }

    private lateinit var wm: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private var root: FrameLayout? = null
    private var bubble: BubbleView? = null
    private var web: WebView? = null
    private var minimized = false
    private var desktop = false
    private var browserWidth = 0
    private var browserHeight = 0
    private var browserX = 0
    private var browserY = 0
    private var browserFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
    private var browserScrollX = 0
    private var browserScrollY = 0
    private var maximized = false
    private var restoreWidth = 0
    private var restoreHeight = 0
    private var restoreX = 0
    private var restoreY = 0
    private val bubbleHandler = Handler(Looper.getMainLooper())
    private val titleHandler = Handler(Looper.getMainLooper())
    private var bubbleCollapsed = false
    private var bubbleOnLeft = true
    private var bubbleAtTop = true
    private var lastOrientation = Configuration.ORIENTATION_UNDEFINED
    private var reloadOnRotate = true
    private var transitioning = false
    private var browserHiddenForFilePicker = false
    private val dp get() = resources.displayMetrics.density
    private fun d(n: Int) = (n * dp).toInt()
    private val barHeight get() = d(24)
    private val bubbleSize get() = d(36)
    private val bubbleHalfSize get() = d(18)
    private val pageZoomLevels = intArrayOf(25, 33, 50, 67, 75, 80, 85, 90, 100, 110, 125, 150, 175, 200, 250, 300, 400, 500)
    private var pageZoomPercent = 85

    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int = START_STICKY

    override fun onCreate() {
        super.onCreate()
        setTileActive(true)
        lastOrientation = resources.configuration.orientation
        val settings = getSharedPreferences("settings", MODE_PRIVATE)
        reloadOnRotate = settings.getBoolean("reload_on_rotate", true)
        desktop = settings.getBoolean("desktop_mode", false)
        createChannel()
        startForeground(7, Notification.Builder(this, "floating_browser")
            .setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle("Floating Browser")
            .setContentText("Browser overlay is running").build())
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        showBrowser()
    }

    private fun layoutParams(width: Int, height: Int) = WindowManager.LayoutParams(
        width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START; x = d(16); y = d(80) }

    private fun showBrowser() {
        minimized = false
        val view = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            foreground = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(1, Color.BLACK)
            }
        }
        view.setOnApplyWindowInsetsListener { _, insets ->
            if (!minimized) view.post { fitToDisplay() }
            insets
        }
        val address = TextView(this).apply {
            text = "Bookmarks"; textSize = 10f; gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE); isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
            tag = "address"
        }
        val cookies = CookieManager.getInstance().apply { setAcceptCookie(true) }
        val page = object : WebView(this) {
            private var backDismissedKeyboard = false

            override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
                if (keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && isKeyboardVisible(this)) {
                        backDismissedKeyboard = true
                        hideWebKeyboard(this)
                        return true
                    }
                    if (event.action == KeyEvent.ACTION_UP && backDismissedKeyboard) {
                        backDismissedKeyboard = false
                        return true
                    }
                }
                return super.onKeyPreIme(keyCode, event)
            }
        }.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.userAgentString = desktopUserAgent()
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            setInitialScale(pageZoomPercent)
            cookies.setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    view.setInitialScale(pageZoomPercent)
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return false
                    return handleBookmarkAction(view, request.url.toString())
                }

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                    return handleBookmarkAction(view, url)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    address.text = pageTitle(view.title, url)
                    cookies.flush()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView, title: String?) {
                    address.text = pageTitle(title, view.url)
                }

                override fun onShowFileChooser(
                    view: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: WebChromeClient.FileChooserParams
                ): Boolean = FileChooserActivity.launch(
                    this@FloatingBrowserService,
                    fileChooserParams.createIntent(),
                    filePathCallback
                )
            }
            isFocusableInTouchMode = true
            // A non-focusable overlay can receive taps, but WebView cannot ask the
            // input method for a keyboard. Become focusable before WebView handles
            // the touch so HTML search, login, and other form fields work normally.
            setOnTouchListener { touched, event ->
                if (event.action == MotionEvent.ACTION_DOWN) enableWebInput(touched)
                false
            }
            loadHome(this)
        }
        web = page
        view.addView(page, FrameLayout.LayoutParams(-1, -1).apply { topMargin = barHeight })

        val bar = FrameLayout(this).apply { setBackgroundColor(Color.rgb(82, 82, 82)) }
        address.setOnTouchListener(titleBarTouch(address, bar, view, page))
        bar.addView(address, FrameLayout.LayoutParams(-1, barHeight).apply { leftMargin = d(108); rightMargin = d(83) })
        val left = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        left.addView(topButton("☰", Color.rgb(255, 152, 0), 22) { toggleMenu(view, page) })
        left.addView(topButton("‹") {
            if (!hideWebKeyboard(page) && page.canGoBack()) page.goBack()
        })
        left.addView(topButton("›") { if (page.canGoForward()) page.goForward() })
        left.addView(topButton("−", width = 22) { changePageZoom(page, -1) })
        left.addView(topButton("+", width = 22) { changePageZoom(page, 1) })
        bar.addView(left, FrameLayout.LayoutParams(d(102), barHeight, Gravity.START))

        val right = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        right.addView(topButton("□", Color.rgb(255, 193, 7)) { toggleMaximize() })
        right.addView(View(this), LinearLayout.LayoutParams(d(4), barHeight))
        right.addView(topButton("—", Color.rgb(76, 175, 80), 32) { minimize() })
        right.addView(View(this), LinearLayout.LayoutParams(d(5), barHeight))
        right.addView(topButton("×", Color.rgb(244, 67, 54)) { confirmClose(view) })
        bar.addView(right, FrameLayout.LayoutParams(d(77), barHeight, Gravity.END))
        view.addView(bar, FrameLayout.LayoutParams(-1, barHeight, Gravity.TOP))

        val handle = TextView(this).apply { text = "◢"; textSize = 18f; setTextColor(Color.DKGRAY); gravity = Gravity.CENTER }
        view.addView(handle, FrameLayout.LayoutParams(d(28), d(28), Gravity.BOTTOM or Gravity.END))
        drag(handle, true)
        if (::params.isInitialized) {
            params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            params = layoutParams(1, 1)
            maximized = false
            loadGeometry()
        }
        root = view
        wm.addView(view, params)
        fitToDisplay()
    }

    private fun enableWebInput(view: View) {
        if (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            root?.let { wm.updateViewLayout(it, params) }
            view.requestFocusFromTouch()
        }
    }

    private fun isKeyboardVisible(view: View): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            view.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
        ) return true

        val visibleFrame = Rect()
        view.getWindowVisibleDisplayFrame(visibleFrame)
        return resources.displayMetrics.heightPixels - visibleFrame.bottom > d(120)
    }

    private fun hideWebKeyboard(view: View): Boolean {
        if (!isKeyboardVisible(view)) return false
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(view.windowToken, 0)
        return true
    }

    fun hideBrowserForFilePicker() {
        val browser = root ?: return
        if (minimized || browserHiddenForFilePicker || !browser.isAttachedToWindow) return
        wm.removeViewImmediate(browser)
        browserHiddenForFilePicker = true
    }

    fun restoreBrowserAfterFilePicker() {
        if (!browserHiddenForFilePicker) return
        val browser = root ?: return
        browserHiddenForFilePicker = false
        if (minimized || browser.isAttachedToWindow) return
        wm.addView(browser, params)
        fitToDisplay()
    }

    @Suppress("DEPRECATION")
    private fun safeDisplayBounds(): Rect {
        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val windowInsets = metrics.windowInsets
            val cutout = windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
            val status = if (windowInsets.isVisible(WindowInsets.Type.statusBars()))
                windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()) else android.graphics.Insets.NONE
            val navigation = if (windowInsets.isVisible(WindowInsets.Type.navigationBars()))
                windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()) else android.graphics.Insets.NONE
            Rect(
                metrics.bounds.left + maxOf(cutout.left, navigation.left),
                metrics.bounds.top + status.top,
                metrics.bounds.right - maxOf(cutout.right, navigation.right),
                metrics.bounds.bottom - navigation.bottom
            )
        } else {
            val size = android.graphics.Point()
            wm.defaultDisplay.getSize(size)
            Rect(0, 0, size.x, size.y)
        }
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            // Use the left edge fully; permanently reserve the right edge for rounded corners/navigation.
            bounds.left = 0
            bounds.right -= d(40)
        }
        return bounds
    }

    private fun fitToDisplay(update: Boolean = true) {
        val safe = safeDisplayBounds()
        if (maximized) {
            params.width = safe.width(); params.height = safe.height(); params.x = safe.left; params.y = safe.top
        } else {
            params.width = min(params.width, safe.width())
            params.height = min(params.height, safe.height())
            params.x = params.x.coerceIn(safe.left, maxOf(safe.left, safe.right - params.width))
            params.y = params.y.coerceIn(safe.top, maxOf(safe.top, safe.bottom - params.height))
        }
        if (update) current()?.let { wm.updateViewLayout(it, params) }
    }

    private fun geometryKey(orientation: Int = resources.configuration.orientation) =
        if (orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"

    private fun loadGeometry() {
        val safe = safeDisplayBounds()
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val prefs = getSharedPreferences("geometry", MODE_PRIVATE)
        val key = geometryKey()
        val defaultWidth = (safe.width() * if (landscape) 0.45f else 0.80f).toInt()
        val defaultHeight = (safe.height() * if (landscape) 0.80f else 0.60f).toInt()
        params.width = prefs.getInt("${key}_width", defaultWidth)
        params.height = prefs.getInt("${key}_height", defaultHeight)
        params.x = prefs.getInt("${key}_x", safe.left)
        params.y = prefs.getInt("${key}_y", safe.top)
        fitToDisplay(false)
    }

    private fun saveGeometry(orientation: Int = resources.configuration.orientation) {
        if (maximized || minimized) return
        val key = geometryKey(orientation)
        getSharedPreferences("geometry", MODE_PRIVATE).edit()
            .putInt("${key}_width", params.width).putInt("${key}_height", params.height)
            .putInt("${key}_x", params.x).putInt("${key}_y", params.y).apply()
    }

    private fun loadBubblePosition() {
        val safe = safeDisplayBounds()
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val prefs = getSharedPreferences("bubble", MODE_PRIVATE)
        val key = geometryKey()
        params.x = prefs.getInt("${key}_x", safe.left)
        params.y = prefs.getInt("${key}_y", if (landscape) safe.top else (safe.top + safe.bottom - params.height) / 2)
        if (landscape) {
            bubbleAtTop = params.y + params.height / 2 < (safe.top + safe.bottom) / 2
            params.y = if (bubbleAtTop) safe.top else safe.bottom - params.height
            params.x = params.x.coerceIn(safe.left, maxOf(safe.left, safe.right - params.width))
        } else {
            bubbleOnLeft = params.x + params.width / 2 < (safe.left + safe.right) / 2
            params.x = if (bubbleOnLeft) safe.left else safe.right - params.width
            params.y = params.y.coerceIn(safe.top, maxOf(safe.top, safe.bottom - params.height))
        }
    }

    private fun saveBubblePosition(orientation: Int = resources.configuration.orientation) {
        if (!minimized) return
        val key = geometryKey(orientation)
        getSharedPreferences("bubble", MODE_PRIVATE).edit()
            .putInt("${key}_x", params.x).putInt("${key}_y", params.y).apply()
    }

    private fun animateRootBounds(fromX: Int, fromY: Int, fromWidth: Int, fromHeight: Int) {
        val browser = root ?: return
        val toX = params.x; val toY = params.y; val toWidth = params.width; val toHeight = params.height
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            addUpdateListener {
                val progress = it.animatedValue as Float
                params.x = (fromX + (toX - fromX) * progress).toInt()
                params.y = (fromY + (toY - fromY) * progress).toInt()
                params.width = (fromWidth + (toWidth - fromWidth) * progress).toInt()
                params.height = (fromHeight + (toHeight - fromHeight) * progress).toInt()
                wm.updateViewLayout(browser, params)
            }
            start()
        }
    }

    private fun toggleMaximize() {
        if (minimized || root == null) return
        val fromX = params.x; val fromY = params.y; val fromWidth = params.width; val fromHeight = params.height
        if (!maximized) {
            restoreWidth = params.width; restoreHeight = params.height
            restoreX = params.x; restoreY = params.y
            maximized = true
        } else {
            params.width = restoreWidth; params.height = restoreHeight
            params.x = restoreX; params.y = restoreY
            maximized = false
        }
        fitToDisplay(false)
        animateRootBounds(fromX, fromY, fromWidth, fromHeight)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val orientationChanged = lastOrientation != Configuration.ORIENTATION_UNDEFINED && lastOrientation != newConfig.orientation
        val oldOrientation = lastOrientation
        lastOrientation = newConfig.orientation
        if (orientationChanged) {
            if (minimized) saveBubblePosition(oldOrientation)
            else if (!maximized) saveGeometry(oldOrientation)

            val wasMaximized = maximized
            maximized = false
            loadGeometry()
            if (minimized) {
                browserWidth = params.width; browserHeight = params.height
                browserX = params.x; browserY = params.y
            }
            if (wasMaximized) {
                restoreWidth = params.width; restoreHeight = params.height
                restoreX = params.x; restoreY = params.y
                maximized = true
            }

            if (minimized) {
                params.width = bubbleSize; params.height = bubbleSize
                loadBubblePosition()
                if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                    if (bubbleCollapsed) collapseBubble() else expandBubble()
                } else if (bubbleCollapsed) {
                    collapseBubble()
                } else {
                    bubble?.let { wm.updateViewLayout(it, params) }
                }
            } else {
                fitToDisplay()
            }
        } else {
            fitToDisplay()
        }
        if (orientationChanged && reloadOnRotate && !minimized) web?.reload()
    }

    private fun button(label: String, color: Int = Color.WHITE, action: () -> Unit) = TextView(this).apply {
        text = label; textSize = 18f; gravity = Gravity.CENTER; setTextColor(color)
        setOnClickListener { action() }; layoutParams = LinearLayout.LayoutParams(d(32), d(28))
    }

    private fun topButton(label: String, color: Int = Color.WHITE, width: Int = 18, action: () -> Unit) =
        button(label, color, action).apply { textSize = 12f; layoutParams = LinearLayout.LayoutParams(d(width), barHeight) }

    private fun titleBarTouch(title: View, bar: FrameLayout, parent: FrameLayout, page: WebView) = object : View.OnTouchListener {
        var startX = 0; var startY = 0; var downX = 0f; var downY = 0f; var armed = false
        var dragBounds: Rect? = null
        val armMove = Runnable {
            armed = true
            bar.setBackgroundColor(Color.rgb(255, 152, 0))
        }
        override fun onTouch(view: View, event: MotionEvent): Boolean = when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = params.x; startY = params.y; downX = event.rawX; downY = event.rawY; armed = false
                dragBounds = safeDisplayBounds()
                titleHandler.postDelayed(armMove, 400)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (armed) {
                    val safe = dragBounds ?: safeDisplayBounds()
                    params.x = (startX + (event.rawX - downX).toInt())
                        .coerceIn(safe.left, maxOf(safe.left, safe.right - params.width))
                    params.y = (startY + (event.rawY - downY).toInt())
                        .coerceIn(safe.top, maxOf(safe.top, safe.bottom - params.height))
                    root?.let { wm.updateViewLayout(it, params) }
                } else if (abs(event.rawX - downX) > d(6) || abs(event.rawY - downY) > d(6)) {
                    titleHandler.removeCallbacks(armMove)
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                titleHandler.removeCallbacks(armMove)
                dragBounds = null
                bar.setBackgroundColor(Color.rgb(82, 82, 82))
                if (armed) saveGeometry() else if (event.action == MotionEvent.ACTION_UP) urlEditor(parent, page)
                true
            }
            else -> true
        }
    }

    private fun toggleMenu(parent: FrameLayout, page: WebView) {
        val old = parent.findViewWithTag<View>("menu")
        if (old != null) {
            parent.removeView(old)
            parent.findViewWithTag<View>("menu_dismiss")?.let { parent.removeView(it) }
            return
        }
        val dismiss = View(this).apply { tag = "menu_dismiss" }
        val menu = LinearLayout(this).apply {
            tag = "menu"; orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(38, 42, 48))
                cornerRadius = d(4).toFloat()
                setStroke(d(1), Color.rgb(86, 94, 104))
            }
            elevation = d(8).toFloat()
        }
        fun closeMenu() {
            parent.removeView(menu)
            parent.findViewWithTag<View>("menu_dismiss")?.let { parent.removeView(it) }
        }
        dismiss.setOnClickListener { closeMenu() }
        fun item(name: String, f: () -> Unit) = TextView(this).apply {
            text = name; textSize = 14f; setTextColor(Color.rgb(235, 238, 242)); gravity = Gravity.CENTER_VERTICAL
            setPadding(d(8), 0, d(8), 0)
            setOnClickListener { f(); closeMenu() }
            menu.addView(this, LinearLayout.LayoutParams(d(180), d(34)))
        }
        item("Home") { loadHome(page) }
        item("Back") { if (!hideWebKeyboard(page) && page.canGoBack()) page.goBack() }
        item("Forward") { if (page.canGoForward()) page.goForward() }
        item("Reload") { page.reload() }
        item("Add bookmark") { bookmarkEditor(parent, page) }
        menu.addView(CheckBox(this).apply {
            text = "Desktop mode"; textSize = 14f; setTextColor(Color.rgb(235, 238, 242)); isChecked = desktop
            setPadding(d(4), 0, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                desktop = checked
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("desktop_mode", checked).apply()
                page.settings.userAgentString = desktopUserAgent()
                page.reload()
            }
        }, LinearLayout.LayoutParams(d(180), d(34)))
        menu.addView(CheckBox(this).apply {
            text = "Reload on rotate"; textSize = 14f; setTextColor(Color.rgb(235, 238, 242)); isChecked = reloadOnRotate
            setPadding(d(4), 0, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                reloadOnRotate = checked
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("reload_on_rotate", checked).apply()
            }
        }, LinearLayout.LayoutParams(d(180), d(34)))
        item("Exit") { stopSelf() }
        parent.addView(dismiss, FrameLayout.LayoutParams(-1, -1))
        parent.addView(menu, FrameLayout.LayoutParams(d(180), -2, Gravity.TOP or Gravity.START).apply { leftMargin = d(5); topMargin = barHeight })
        menu.alpha = 0f
        menu.translationY = -d(6).toFloat()
        menu.animate().alpha(1f).translationY(0f).setDuration(180)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    private fun desktopUserAgent(): String {
        val default = WebSettings.getDefaultUserAgent(this)
        return if (desktop) default.replace("Android", "X11; Linux x86_64") else default
    }

    private fun pageTitle(title: String?, url: String?): String =
        if (url?.startsWith(BOOKMARKS_URL) == true) "Bookmarks" else title.orEmpty()

    private fun changePageZoom(page: WebView, direction: Int) {
        val currentIndex = pageZoomLevels.indexOf(pageZoomPercent)
        val nextIndex = (currentIndex + direction).coerceIn(0, pageZoomLevels.lastIndex)
        val previousZoomPercent = pageZoomPercent
        pageZoomPercent = pageZoomLevels[nextIndex]
        page.zoomBy(pageZoomPercent.toFloat() / previousZoomPercent)
    }

    private fun confirmClose(parent: FrameLayout) {
        if (parent.findViewWithTag<View>("close_confirm") != null) return
        val dim = View(this).apply { tag = "close_dismiss"; setBackgroundColor(Color.argb(80, 0, 0, 0)) }
        val panel = LinearLayout(this).apply {
            tag = "close_confirm"; orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE)
            elevation = d(8).toFloat()
        }
        fun dismiss() {
            parent.removeView(panel)
            parent.findViewWithTag<View>("close_dismiss")?.let { parent.removeView(it) }
        }
        dim.setOnClickListener { dismiss() }
        panel.addView(TextView(this).apply {
            text = "Close browser?"; textSize = 14f; setTextColor(Color.DKGRAY); gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, d(34)))
        val actions = LinearLayout(this).apply { gravity = Gravity.CENTER }
        actions.addView(button("No", Color.DKGRAY) { dismiss() }, LinearLayout.LayoutParams(d(48), d(30)))
        actions.addView(button("Close", Color.rgb(220, 50, 47)) { stopSelf() }, LinearLayout.LayoutParams(d(58), d(30)))
        panel.addView(actions, LinearLayout.LayoutParams(-1, d(30)))
        parent.addView(dim, FrameLayout.LayoutParams(-1, -1))
        parent.addView(panel, FrameLayout.LayoutParams(d(170), d(64), Gravity.CENTER))
    }

    private fun urlEditor(parent: FrameLayout, page: WebView) {
        val address = parent.findViewWithTag<TextView>("address") ?: return
        val bar = address.parent as? FrameLayout ?: return
        val old = bar.findViewWithTag<View>("url_editor")
        if (old != null) return
        val priorFlags = params.flags
        val input = EditText(this).apply {
            tag = "url_editor"; setSingleLine(true); imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(page.url); selectAll(); textSize = 12f; gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false; setPadding(0, 0, 0, 0)
            setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); setBackgroundColor(Color.rgb(70, 70, 70))
        }
        var editorOpen = true
        fun close() {
            if (!editorOpen) return
            editorOpen = false
            input.setOnFocusChangeListener(null)
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(input.windowToken, 0)
            bar.removeView(input)
            address.visibility = View.VISIBLE
            params.flags = priorFlags
            wm.updateViewLayout(parent, params)
        }
        fun submit() {
            if (!editorOpen) return
            val typed = input.text.toString().trim()
            val url = when {
                typed.isEmpty() -> null
                typed.startsWith("http://") || typed.startsWith("https://") -> typed
                typed.contains('.') && !typed.any { it.isWhitespace() } -> "https://$typed"
                else -> Uri.Builder().scheme("https").authority("www.google.com")
                    .appendPath("search").appendQueryParameter("q", typed).build().toString()
            }
            close()
            if (url != null) page.loadUrl(url)
        }
        input.setOnEditorActionListener { _, _, _ -> submit(); true }
        input.setOnFocusChangeListener { _, focused -> if (!focused) close() }
        address.visibility = View.GONE
        bar.addView(input, FrameLayout.LayoutParams(-1, barHeight).apply { leftMargin = d(108); rightMargin = d(83) })
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        wm.updateViewLayout(parent, params)
        input.requestFocus()
        input.post { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun defaultBookmarks() = listOf(
            "Google" to "https://www.google.com",
            "Genshin map" to "https://act.hoyolab.com/ys/app/interactive-map/index.html?bbs_presentation_style=no_header&bbs_theme=dark&bbs_theme_device=1&lang=en-us#/map/2?shown_types=&center=81.92,49.26&zoom=-1.50"
        )

    private fun bookmarks(): List<Pair<String, String>> {
        val preferences = getSharedPreferences("bookmarks", MODE_PRIVATE)
        val saved = preferences.getString("items", null) ?: return defaultBookmarks()
        val stored = try {
            val items = JSONArray(saved)
            List(items.length()) { index ->
                val item = items.getJSONObject(index)
                item.getString("name") to item.getString("url")
            }
        } catch (_: Exception) {
            emptyList()
        }
        return if (preferences.getBoolean("managed_items", false)) stored else defaultBookmarks() + stored
    }

    private fun saveBookmarks(items: List<Pair<String, String>>) {
        val stored = JSONArray()
        items.forEach { (name, url) ->
            stored.put(JSONObject().put("name", name).put("url", url))
        }
        getSharedPreferences("bookmarks", MODE_PRIVATE).edit()
            .putString("items", stored.toString())
            .putBoolean("managed_items", true)
            .apply()
    }

    private fun isBookmarksPage(page: WebView) = page.url?.startsWith(BOOKMARKS_URL) == true

    private fun handleBookmarkAction(page: WebView, url: String): Boolean {
        val uri = Uri.parse(url)
        val segments = uri.pathSegments
        if (uri.host?.equals("bookmarks.local", ignoreCase = true) != true ||
            segments.getOrNull(0) != "_bookmark"
        ) return false
        if (!isBookmarksPage(page)) return true

        val index = segments.getOrNull(2)?.toIntOrNull()
        val items = bookmarks().toMutableList()
        if (index == null || index !in items.indices) {
            Toast.makeText(this, "Bookmark no longer exists", Toast.LENGTH_SHORT).show()
            return true
        }
        when (segments.getOrNull(1)) {
            "delete" -> items.removeAt(index)
            "save" -> {
                val newUrl = normalizeBookmarkUrl(uri.getQueryParameter("url").orEmpty())
                if (newUrl == null) {
                    Toast.makeText(this, "Enter a valid website URL", Toast.LENGTH_SHORT).show()
                    return true
                }
                items[index] = items[index].first to newUrl
            }
            else -> return true
        }
        saveBookmarks(items)
        loadHome(page)
        return true
    }

    private fun loadHome(page: WebView) {
        fun safe(value: String) = android.text.TextUtils.htmlEncode(value)
        val links = bookmarks().mapIndexed { index, (name, url) ->
            """
            <div class="bookmark-row">
              <a class="bookmark" href="${safe(url)}">${safe(name)}</a>
              <details class="bookmark-options">
                <summary aria-label="Bookmark options"></summary>
                <div class="bookmark-actions">
                  <div class="bookmark-url-display" title="${safe(url)}">${safe(url)}</div>
                  <input class="bookmark-url-input" value="${safe(url)}" disabled hidden>
                  <div class="bookmark-controls">
                    <button class="bookmark-edit" type="button" onclick="editBookmark(this)">Edit</button>
                    <button class="bookmark-delete" type="button" onclick="deleteBookmark($index)">Delete</button>
                    <button class="bookmark-save" type="button" onclick="saveBookmark(this,$index)" hidden>Save</button>
                    <button class="bookmark-cancel" type="button" onclick="cancelBookmark(this)" hidden>Cancel</button>
                  </div>
                </div>
              </details>
            </div>
            """.trimIndent()
        }.joinToString("").ifEmpty { "<div class=\"empty\">No bookmarks saved.</div>" }
        val help = """
            <details class="help">
              <summary>How to use this app?</summary>
              <table>
                <tr><th>Action</th><th>How</th></tr>
                <tr><td>Move the window</td><td>Long press and drag the top strip/title bar</td></tr>
                <tr><td>Resize</td><td>Drag the bottom-right corner handle</td></tr>
                <tr><td>Zoom</td><td>Zoom +/- buttons at the top left (25%–500%)</td></tr>
                <tr><td>Menu</td><td>Menu button at the top left</td></tr>
                <tr><td>Minimize</td><td>Button at the top right; becomes a draggable bubble</td></tr>
                <tr><td>Close</td><td>X button at the top right</td></tr>
              </table>
            </details>
        """.trimIndent()
        val html = """
            <html><head><meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              * { box-sizing:border-box; }
              body { margin:0; padding:16px; background:#f4f4f4; font-family:sans-serif; }
              .help { margin:0 0 10px; padding:9px 11px; background:#ffffff; color:#303030;
                font-size:12px; border-radius:8px; border-left:4px solid #f59e0b;
                box-shadow:0 1px 3px rgba(0,0,0,.12); }
              .help summary { position:relative; padding-right:20px; font-weight:600; cursor:pointer;
                list-style:none; }
              .help summary::-webkit-details-marker { display:none; }
              .help summary::after { content:"⌄"; position:absolute; right:0; }
              .help[open] summary::after { content:"⌃"; }
              .help table { width:100%; margin-top:8px; border-collapse:collapse; text-align:left; font-size:12px; }
              .help th, .help td { padding:4px 3px; vertical-align:top; border-top:1px solid #eeeeee; }
              .help th:first-child, .help td:first-child { width:34%; }
              .bookmark-row { position:relative; margin:0 0 8px; }
              .bookmark-row:focus-within { z-index:5; }
              .bookmark { display:block; min-width:0; margin:0; padding:10px 50px 10px 12px; background:#ffffff; color:#303030;
                text-decoration:none; font-size:14px; border-radius:8px; border-left:4px solid #f59e0b;
                box-shadow:0 1px 3px rgba(0,0,0,.12); }
              .bookmark-options { position:absolute; top:0; right:0; width:38px; margin:0; }
              .bookmark-options summary { display:flex; width:38px; height:38px; align-items:center; justify-content:center;
                cursor:pointer; list-style:none; color:#303030; background:#ffffff; border-radius:0 8px 8px 0; }
              .bookmark-options summary::-webkit-details-marker { display:none; }
              .bookmark-options summary::after { content:"⌄"; }
              .bookmark-options[open] summary::after { content:"⌃"; }
              .bookmark-actions { position:absolute; top:calc(100% + 2px); right:0; z-index:6; display:flex; flex-direction:column;
                gap:8px; width:min(80vw,320px); max-width:calc(100vw - 16px); padding:9px; background:#ffffff;
                border-radius:8px; box-shadow:0 2px 8px rgba(0,0,0,.22); }
              .bookmark-url-display { width:100%; overflow:hidden; white-space:nowrap; text-overflow:ellipsis;
                padding:8px; color:#303030; background:#f4f4f4; border:1px solid #dddddd; border-radius:4px; }
              .bookmark-url-input { width:100%; padding:8px; color:#303030; background:#ffffff;
                border:1px solid #9aa4b2; border-radius:4px; }
              .bookmark-controls { display:flex; justify-content:flex-end; gap:6px; }
              .bookmark-controls button { padding:7px 11px; color:#ffffff; border:0; border-radius:4px; }
              .bookmark-edit { background:#1976d2; }
              .bookmark-delete { background:#d32f2f; }
              .bookmark-save { background:#388e3c; }
              .bookmark-cancel { background:#616161; }
              [hidden] { display:none !important; }
              .empty { color:#777777; text-align:center; padding:24px; }
            </style>
            <script>
              function editBookmark(button) {
                var panel = button.closest(".bookmark-actions");
                var display = panel.querySelector(".bookmark-url-display");
                var input = panel.querySelector(".bookmark-url-input");
                input.value = display.textContent;
                input.disabled = false;
                input.hidden = false;
                display.hidden = true;
                panel.querySelector(".bookmark-edit").hidden = true;
                panel.querySelector(".bookmark-delete").hidden = true;
                panel.querySelector(".bookmark-save").hidden = false;
                panel.querySelector(".bookmark-cancel").hidden = false;
                input.focus();
              }
              function cancelBookmark(button) {
                var panel = button.closest(".bookmark-actions");
                var display = panel.querySelector(".bookmark-url-display");
                var input = panel.querySelector(".bookmark-url-input");
                input.value = display.textContent;
                input.disabled = true;
                input.hidden = true;
                display.hidden = false;
                panel.querySelector(".bookmark-edit").hidden = false;
                panel.querySelector(".bookmark-delete").hidden = false;
                panel.querySelector(".bookmark-save").hidden = true;
                panel.querySelector(".bookmark-cancel").hidden = true;
              }
              function saveBookmark(button, index) {
                var panel = button.closest(".bookmark-actions");
                var input = panel.querySelector(".bookmark-url-input");
                window.location.href = "https://bookmarks.local/_bookmark/save/" + index +
                  "?url=" + encodeURIComponent(input.value.trim());
              }
              function deleteBookmark(index) {
                window.location.href = "https://bookmarks.local/_bookmark/delete/" + index;
              }
            </style></head><body>$help$links</body></html>
        """.trimIndent()
        page.loadDataWithBaseURL(BOOKMARKS_URL, html, "text/html", "UTF-8", null)
    }

    private fun bookmarkEditor(parent: FrameLayout, page: WebView) {
        val url = page.url
        if (url == null) {
            Toast.makeText(this, "This page has no bookmarkable URL", Toast.LENGTH_SHORT).show()
            return
        }
        showBookmarkEditor(parent, page, null, page.title?.takeIf { it.isNotBlank() } ?: "Bookmark", url)
    }

    private fun showBookmarkEditor(
        parent: FrameLayout,
        page: WebView,
        index: Int?,
        initialName: String,
        initialUrl: String
    ) {
        if (parent.findViewWithTag<View>("bookmark_editor") != null) return
        val priorFlags = params.flags
        val editor = LinearLayout(this).apply {
            tag = "bookmark_editor"
            orientation = LinearLayout.VERTICAL
            setPadding(d(8), d(6), d(8), d(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = d(6).toFloat()
            }
            elevation = d(8).toFloat()
        }
        val name = EditText(this).apply {
            setSingleLine(true)
            hint = "Bookmark name"
            setText(initialName)
            selectAll()
        }
        val url = EditText(this).apply {
            setSingleLine(true)
            hint = "https://example.com"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(initialUrl)
            selectAll()
        }
        var editorOpen = true
        fun close() {
            if (!editorOpen) return
            editorOpen = false
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(editor.windowToken, 0)
            parent.removeView(editor)
            params.flags = priorFlags
            wm.updateViewLayout(parent, params)
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val save = button("Save", Color.DKGRAY) {
            val label = name.text.toString().trim().ifEmpty { "Bookmark" }
            val normalizedUrl = normalizeBookmarkUrl(url.text.toString())
            if (normalizedUrl == null) {
                Toast.makeText(this, "Enter a valid website URL", Toast.LENGTH_SHORT).show()
                return@button
            }
            val items = bookmarks().toMutableList()
            if (index == null) {
                items.add(label to normalizedUrl)
            } else {
                if (index !in items.indices) {
                    Toast.makeText(this, "Bookmark no longer exists", Toast.LENGTH_SHORT).show()
                    close()
                    return@button
                }
                items[index] = label to normalizedUrl
            }
            val returnToHome = isBookmarksPage(page)
            saveBookmarks(items)
            close()
            if (returnToHome) loadHome(page)
        }
        val cancel = button("Cancel", Color.DKGRAY) { close() }
        actions.addView(save, LinearLayout.LayoutParams(d(72), d(36)))
        actions.addView(cancel, LinearLayout.LayoutParams(d(80), d(36)).apply { leftMargin = d(6) })
        editor.addView(name, LinearLayout.LayoutParams(-1, d(44)))
        editor.addView(url, LinearLayout.LayoutParams(-1, d(44)))
        editor.addView(actions, LinearLayout.LayoutParams(-1, d(40)))
        parent.addView(editor, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
            topMargin = barHeight + d(4)
            leftMargin = d(8)
            rightMargin = d(8)
        })
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        wm.updateViewLayout(parent, params)
        name.requestFocus()
        name.post { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(name, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun normalizeBookmarkUrl(value: String): String? {
        val text = value.trim()
        if (text.isEmpty() || text.any { it.isWhitespace() }) return null
        val url = when {
            text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true) -> text
            else -> "https://$text"
        }
        val parsed = Uri.parse(url)
        return url.takeIf {
            (parsed.scheme.equals("http", ignoreCase = true) ||
                parsed.scheme.equals("https", ignoreCase = true)) && !parsed.host.isNullOrBlank()
        }
    }

    private fun drag(v: View, resize: Boolean) = v.setOnTouchListener(object : View.OnTouchListener {
        var x = 0; var y = 0; var w = 0; var h = 0; var downX = 0f; var downY = 0f; var expandedFromHalf = false
        override fun onTouch(view: View, e: MotionEvent): Boolean = when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                if (resize) maximized = false
                expandedFromHalf = !resize && minimized && bubbleCollapsed
                if (expandedFromHalf) expandBubble()
                x = params.x; y = params.y; w = params.width; h = params.height; downX = e.rawX; downY = e.rawY
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (resize) {
                    params.width = maxOf(d(180), w + (e.rawX - downX).toInt())
                    params.height = maxOf(d(180), h + (e.rawY - downY).toInt())
                } else {
                    params.x = x + (e.rawX - downX).toInt()
                    if (minimized && resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                        val safe = safeDisplayBounds()
                        bubbleAtTop = e.rawY < (safe.top + safe.bottom) / 2f
                        params.y = if (bubbleAtTop) safe.top else safe.bottom - params.height
                    } else params.y = y + (e.rawY - downY).toInt()
                }
                current()?.let { wm.updateViewLayout(it, params) }
                true
            }
            MotionEvent.ACTION_UP -> {
                if (!resize && minimized) {
                    if (!expandedFromHalf && abs(e.rawX - downX) < d(4).toFloat() && abs(e.rawY - downY) < d(4).toFloat()) {
                        bubbleHandler.removeCallbacksAndMessages(null)
                        openFromBubble()
                    } else {
                        saveBubblePosition()
                        scheduleBubbleCollapse()
                    }
                } else if (!minimized) saveGeometry()
                true
            }
            else -> true
        }
    })
    private fun current(): View? = if (minimized) bubble else root
    private fun minimize() {
        val browser = root ?: return
        if (transitioning) return
        transitioning = true
        browserWidth = params.width; browserHeight = params.height; browserFlags = params.flags
        browserX = params.x; browserY = params.y
        saveGeometry()
        browserScrollX = web?.scrollX ?: 0; browserScrollY = web?.scrollY ?: 0
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(browser.windowToken, 0)
        browser.animate().cancel()
        browser.animate().scaleX(0.2f).scaleY(0.2f).alpha(0f).setDuration(180).withEndAction {
            // Detach while still transparent; resetting it before removal can flash one full-size frame.
            wm.removeViewImmediate(browser)
            showMinimizedBubble()
            transitioning = false
        }.start()
    }

    private fun showMinimizedBubble() {
        minimized = true
        bubbleCollapsed = false
        bubble = BubbleView(this).apply { elevation = d(4).toFloat() }
        params.width = bubbleSize; params.height = bubbleSize
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        loadBubblePosition()
        drag(bubble!!, false)
        bubble!!.alpha = 0f; bubble!!.scaleX = 0.6f; bubble!!.scaleY = 0.6f
        wm.addView(bubble, params)
        bubble!!.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).start()
        scheduleBubbleCollapse()
    }

    private fun openFromBubble() {
        val icon = bubble
        if (icon == null) { restoreBrowser(); return }
        icon.animate().cancel()
        icon.animate().scaleX(0.2f).scaleY(0.2f).alpha(0f).setDuration(140).withEndAction {
            wm.removeView(icon)
            bubble = null
            restoreBrowser()
        }.start()
    }

    private fun scheduleBubbleCollapse() {
        bubbleHandler.removeCallbacksAndMessages(null)
        bubbleHandler.postDelayed({ collapseBubble() }, 2_000)
    }

    private fun collapseBubble() {
        val icon = bubble ?: return
        if (!minimized) return
        val safe = safeDisplayBounds()
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape) {
            bubbleAtTop = params.y + params.height / 2 < (safe.top + safe.bottom) / 2
            bubbleCollapsed = true
            icon.half = true; icon.horizontal = true; icon.onTop = bubbleAtTop
            params.width = bubbleSize; params.height = bubbleHalfSize
            params.y = if (bubbleAtTop) safe.top else safe.bottom - params.height
            params.x = params.x.coerceIn(safe.left, maxOf(safe.left, safe.right - params.width))
            wm.updateViewLayout(icon, params)
            saveBubblePosition()
            return
        }
        bubbleOnLeft = params.x + params.width / 2 < (safe.left + safe.right) / 2
        bubbleCollapsed = true
        icon.half = true; icon.horizontal = false; icon.onLeft = bubbleOnLeft
        params.width = bubbleHalfSize; params.height = bubbleSize
        params.x = if (bubbleOnLeft) safe.left else safe.right - params.width
        params.y = params.y.coerceIn(safe.top, maxOf(safe.top, safe.bottom - params.height))
        wm.updateViewLayout(icon, params)
        saveBubblePosition()
    }

    private fun expandBubble() {
        val icon = bubble ?: return
        val safe = safeDisplayBounds()
        bubbleCollapsed = false
        icon.half = false
        params.width = bubbleSize
        params.height = bubbleSize
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            params.x = params.x.coerceIn(safe.left, maxOf(safe.left, safe.right - params.width))
            params.y = if (bubbleAtTop) safe.top else safe.bottom - params.height
        } else {
            params.x = if (bubbleOnLeft) safe.left else safe.right - params.width
            params.y = params.y.coerceIn(safe.top, maxOf(safe.top, safe.bottom - params.height))
        }
        wm.updateViewLayout(icon, params)
    }
    private fun restoreBrowser() {
        val browser = root ?: return
        minimized = false; bubbleCollapsed = false
        params.width = browserWidth; params.height = browserHeight
        params.x = browserX; params.y = browserY
        params.flags = browserFlags
        browser.alpha = 0f; browser.scaleX = 0.2f; browser.scaleY = 0.2f
        wm.addView(browser, params)
        fitToDisplay()
        browser.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
        web?.let { page -> page.post {
            page.requestLayout()
            page.scrollTo(browserScrollX, browserScrollY)
            page.invalidate()
        }
        }
    }
    override fun onDestroy() {
        bubbleHandler.removeCallbacksAndMessages(null)
        titleHandler.removeCallbacksAndMessages(null)
        FileChooserActivity.cancelPending(restoreBrowser = false)
        CookieManager.getInstance().flush()
        saveGeometry()
        if (minimized) bubble?.let { wm.removeView(it) }
        else root?.takeIf { it.isAttachedToWindow }?.let { wm.removeView(it) }
        web?.destroy()
        setTileActive(false)
        super.onDestroy()
    }
    private fun setTileActive(active: Boolean) {
        getSharedPreferences("tile", MODE_PRIVATE).edit().putBoolean("active", active).apply()
        TileService.requestListeningState(this, ComponentName(this, FloatingBrowserTileService::class.java))
    }
    private fun createChannel() { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(NotificationChannel("floating_browser", "Floating browser", NotificationManager.IMPORTANCE_LOW)) }
}

class FileChooserActivity : Activity() {
    companion object {
        private const val REQUEST_FILE = 1
        private const val EXTRA_CHOOSER_INTENT = "chooser_intent"
        private var pendingCallback: ValueCallback<Array<Uri>>? = null
        private var pendingService: FloatingBrowserService? = null

        fun launch(
            service: FloatingBrowserService,
            chooserIntent: Intent,
            callback: ValueCallback<Array<Uri>>
        ): Boolean {
            cancelPending()
            pendingCallback = callback
            pendingService = service
            service.hideBrowserForFilePicker()
            return try {
                service.startActivity(
                    Intent(service, FileChooserActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(EXTRA_CHOOSER_INTENT, chooserIntent)
                )
                true
            } catch (_: ActivityNotFoundException) {
                cancelPending()
                Toast.makeText(service, "Unable to open file picker", Toast.LENGTH_SHORT).show()
                false
            }
        }

        fun cancelPending(restoreBrowser: Boolean = true) {
            val callback = pendingCallback
            val service = pendingService
            pendingCallback = null
            pendingService = null
            callback?.onReceiveValue(null)
            if (restoreBrowser) service?.restoreBrowserAfterFilePicker()
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        @Suppress("DEPRECATION")
        val chooserIntent = intent.getParcelableExtra<Intent>(EXTRA_CHOOSER_INTENT)
        if (chooserIntent == null) {
            cancelPending()
            Toast.makeText(this, "Unable to open file picker", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            startActivityForResult(chooserIntent, REQUEST_FILE)
        } catch (_: ActivityNotFoundException) {
            cancelPending()
            Toast.makeText(this, "Unable to open file picker", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FILE) return
        val result = if (resultCode == RESULT_OK && data != null) {
            val selectedUris = ArrayList<Uri>()
            val selectedItems = data.clipData
            if (selectedItems != null) {
                for (index in 0 until selectedItems.itemCount) {
                    selectedItems.getItemAt(index).uri?.let(selectedUris::add)
                }
            } else {
                data.data?.let(selectedUris::add)
            }
            selectedUris.takeIf { it.isNotEmpty() }?.toTypedArray()
        } else {
            null
        }
        val callback = pendingCallback
        val service = pendingService
        pendingCallback = null
        pendingService = null
        service?.restoreBrowserAfterFilePicker()
        callback?.onReceiveValue(result)
        finish()
    }
}

private class BubbleView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var half = false
    var onLeft = true
    var horizontal = false
    var onTop = true

    override fun onDraw(canvas: Canvas) {
        val radius = if (horizontal) width / 2f else height / 2f
        val centerX = if (half && !horizontal) if (onLeft) 0f else width.toFloat() else width / 2f
        val centerY = if (half && horizontal) if (onTop) 0f else height.toFloat() else height / 2f
        paint.color = Color.rgb(255, 152, 0)
        canvas.drawCircle(centerX, centerY, radius, paint)
        if (!half) {
            paint.color = Color.WHITE
            canvas.drawCircle(centerX, centerY, radius / 5f, paint)
        }
    }
}

class FloatingBrowserTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshState()
    }

    override fun onClick() {
        super.onClick()
        val launch = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Settings.canDrawOverlays(this)) {
            startForegroundService(Intent(this, FloatingBrowserService::class.java))
            qsTile.state = Tile.STATE_ACTIVE
            qsTile.updateTile()
        } else {
            startActivityAndCollapse(launch)
        }
    }

    private fun refreshState() {
        qsTile.state = if (getSharedPreferences("tile", MODE_PRIVATE).getBoolean("active", false))
            Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qsTile.updateTile()
    }
}
