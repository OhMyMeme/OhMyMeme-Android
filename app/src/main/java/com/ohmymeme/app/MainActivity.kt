package com.ohmymeme.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import android.text.Editable
import android.text.Spannable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.animation.PathInterpolator
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private val TAG = "OhMyMeme/MainActivity"

    private val executor = Executors.newSingleThreadExecutor()
    private val syncExecutor = Executors.newSingleThreadExecutor()
    private var currentKeyword = ""
    /** 剪贴板模式：off / foreground / focus */
    private var clipboardMode = "off"
    /** 回到前台后等待窗口重新获得焦点再读取剪贴板 */
    private var pendingForegroundPaste = false
    private var activeCollectionId: Long? = null
    private val activeTags = mutableSetOf<String>()
    private val expandedSidebarIds = mutableSetOf<Long>()
    private var sortModeEnabled = false
    private var sortOrder = "manifest"
    private var manageMode = false
    private lateinit var btnSortManifest: ImageView
    private lateinit var btnSortName: TextView
    private lateinit var syncTransferWrap: FrameLayout
    private lateinit var syncTransferRing: TransferRingView
    private val syncTransferHandler = Handler(Looper.getMainLooper())
    private val selectedIds = mutableSetOf<Long>()
    private var latestReloadId = 0L
    private val searchHandler = Handler(Looper.getMainLooper())
    private val searchReload = Runnable { reloadData() }
    private val warmUpHandler = Handler(Looper.getMainLooper())
    private val migrationWaitHandler = Handler(Looper.getMainLooper())
    private var migrationWaitDialog: AlertDialog? = null
    private val migrationWaitPoll = object : Runnable {
        override fun run() {
            if (!StorageMigrator.isMigrating()) {
                migrationWaitDialog?.dismiss()
                migrationWaitDialog = null
                reloadData()
                return
            }
            migrationWaitHandler.postDelayed(this, 500)
        }
    }
    /** 上次渲染网格时的视图标识，相同则说明只是数据刷新，需要保持滚动位置 */
    private var renderedViewKey: String? = null
    /** 侧栏收起期间记录过最近使用，展开时需补刷一次计数 */
    private var sidebarBarsDirty = false
    /** 刷新待定的锚点跳过文件名：刷新被后续刷新取代时由接替者沿用（该卡片会移到最近使用首位） */
    private var pendingAnchorSkipFilename: String? = null
    /** 上一次刷新登记的锚点：布局还没消费就又刷新时，按身份在新列表里重新解析，避免按旧行号错位 */
    private var pendingScrollAnchor: ScrollAnchor? = null
    private var qqExportEntries: List<QqCacheImporter.Entry> = emptyList()
    private var sidebarSwipeActive = false
    private var sidebarSwipeClosing = false
    private var sidebarSwipeConsumeUp = false
    private var sidebarSwipeX = 0f
    private var sidebarSwipeY = 0f
    private var sidebarOpen = false
    private var sidebarAnimator: ValueAnimator? = null
    // 抽屉当前位移比例：0 = 完全展开，1 = 完全收起。按比例而非像素记录，
    // 宽度变化（旋转/分屏）时动画无需按旧坐标重算，直接按新宽度换算位移。
    private var sidebarOffset = 1f
    /** 抽屉打开时系统返回键先收起抽屉，不直接退出主界面 */
    private val sidebarBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (sidebarOpen) animateSidebar(false)
        }
    }

    companion object {
        private const val COLLECTION_FAVORITES = -2L
        private const val COLLECTION_RECENT = -3L
        private const val COLLECTION_UNCATEGORIZED = -4L
        private const val EDGE_SWIPE_START_DP = 16
        private const val EDGE_SWIPE_DISTANCE_DP = 64
        // 侧栏宽度 = 内容区宽 × 0.55/(1+0.55)，与旧版 layout_weight 比例一致
        private const val SIDEBAR_WIDTH_RATIO = 0.55f
        private const val SIDEBAR_ANIM_MS = 180L
        private const val SEARCH_DEBOUNCE_MS = 250L
        private const val WARM_UP_DELAY_MS = 1500L
        private const val MAX_AUTO_PASTE_CHARS = 500
        // 与桌面端 #sidebar 的 width 过渡曲线一致（cubic-bezier(0.2, 0.8, 0.2, 1)）
        private val SIDEBAR_INTERPOLATOR = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
        private val SORT_MODES = setOf("manifest", "manifest_desc", "name_asc", "name_desc")
    }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            handlePickResult(result.resultCode, result.data)
        }
    private val galleryLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            handlePickResult(result.resultCode, result.data)
        }
    private val photoPickerLauncher =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            if (uris.isNotEmpty()) doImport(uris)
        }
    private val setupGuideLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) reloadData()
        }
    private val settingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) startCloudDirect()
        }
    private val qqExportTreeLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = if (result.resultCode == RESULT_OK) result.data?.data else null
            val entries = qqExportEntries
            qqExportEntries = emptyList()
            if (uri != null && entries.isNotEmpty()) runQqExport(uri, entries)
        }
    private val qqPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == ShizukuBridge.PERMISSION_REQUEST_CODE) {
                runOnUiThread {
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        beginQqScan()
                    } else {
                        toast(getString(R.string.qq_permission_denied))
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        onBackPressedDispatcher.addCallback(this, sidebarBackCallback)
        Shizuku.addRequestPermissionResultListener(qqPermissionListener)

        setupLogo()
        setupTitleButtons()
        setupBars()
        setupSearch()
        setupSortOrder()
        setupSyncTransfer()
        setupSwipeRefresh()
        ensureFirstRunSetup()
        autoSyncIfConfigured { checkDuplicateCollectionsOnce() }
        startCloudDirect()
        autoUpdateIfDue()
        handleIncomingIntent(intent)
        executor.execute {
            StoragePaths.applyGalleryVisibility(applicationContext)
            Thumbnailer.migrateLegacy(applicationContext)
        }
        warmUpHandler.postDelayed({ ThumbLoader.warmUp(applicationContext) }, WARM_UP_DELAY_MS)
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(qqPermissionListener)
        searchHandler.removeCallbacks(searchReload)
        warmUpHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            pendingForegroundPaste = false
            return
        }
        if (pendingForegroundPaste) consumeForegroundPaste()
    }

    override fun onTopResumedActivityChanged(isTopResumed: Boolean) {
        super.onTopResumedActivityChanged(isTopResumed)
        if (!isTopResumed) return
        // 系统悬浮窗中切换焦点可能只回调 top-resumed，不回调 onResume
        if (clipboardMode == "foreground" && !StoragePaths.isFirstRun(this)) {
            pendingForegroundPaste = true
            window.decorView.post { if (hasWindowFocus()) consumeForegroundPaste() }
        }
    }

    /** 应用回到前台时按配置读取一次剪贴板；Android 10+ 需窗口获得焦点后才能读 */
    private fun consumeForegroundPaste() {
        pendingForegroundPaste = false
        if (clipboardMode != "foreground") return
        pasteClipboardToSearch(replace = true)
    }

    private fun pasteClipboardToSearch(replace: Boolean) {
        if (clipboardMode == "off") return
        val search = findViewById<EditText>(R.id.et_search)
        if (!replace && search.text.isNotEmpty()) return
        val text = clipboardText()?.trim().orEmpty()
        if (text.isEmpty() || text.codePointCount(0, text.length) > MAX_AUTO_PASTE_CHARS) return
        if (search.text.toString() == text) return
        search.setText(text)
        search.setSelection(text.length)
    }

    private fun clipboardText(): String? {
        return try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
            val clip = cm.primaryClip ?: return null
            for (i in 0 until clip.itemCount) {
                val text = clip.getItemAt(i).text
                if (!text.isNullOrBlank()) return text.toString()
            }
            null
        } catch (e: Exception) {
            android.util.Log.w(TAG, "clipboard read failed: $e")
            null
        }
    }

    /** 云端直接使用：先用缓存清单渲染云行，再后台刷新清单/预取缩略图/补传缩略图 */
    private fun startCloudDirect() {
        reloadData()
        val cfg = ConfigStore.get(this)
        val on = cfg.optBoolean("cloud_direct", true) &&
            cfg.optString("sync_type", "").isNotEmpty()
        if (!on) return
        val prefetchAllowed = isCloudThumbPrefetchAllowed()
        executor.execute {
            try {
                CloudSync.refreshCloudManifest(this)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "cloud manifest refresh failed: $e")
            }
            runOnUiThread { reloadData() }
            syncExecutor.execute {
                if (prefetchAllowed) {
                    try {
                        CloudSync.prefetchCloudThumbs(this)
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "cloud thumb prefetch failed: $e")
                    }
                }
                try {
                    CloudSync.autoPushThumbs(this)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "cloud thumb auto-push failed: $e")
                }
            }
        }
    }

    /** 启动批预取门控：移动网络且开关关闭时跳过；WiFi 不受限；滚动按需加载不受此门控影响 */
    private fun isCloudThumbPrefetchAllowed(): Boolean {
        val cfg = ConfigStore.get(this)
        if (cfg.optBoolean("cloud_thumb_mobile_data", false)) return true
        return !isOnMobileData()
    }

    private fun isOnMobileData(): Boolean {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        } catch (e: SecurityException) {
            // 缺少 ACCESS_NETWORK_STATE 时按非移动网络处理，不能因网络状态查询中断启动
            android.util.Log.w(TAG, "network state unavailable: $e")
            false
        }
    }

    /** 启动自动检查更新：24h 内只检查一次，有新版才弹窗（对齐桌面端启动检查） */
    private fun autoUpdateIfDue() {
        if (StoragePaths.isFirstRun(this)) return
        if (!UpdateChecker.shouldCheck(this)) return
        UpdateChecker.markChecked(this)
        val current = currentVersionName()
        executor.execute {
            val info = UpdateChecker.checkLatest(current)
            if (info.error.isEmpty() && info.hasUpdate) {
                runOnUiThread { showUpdateDialog(info) }
            }
        }
    }

    private fun currentVersionName(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    private fun showUpdateDialog(info: UpdateChecker.UpdateInfo) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_available))
            .setMessage(getString(R.string.update_message, info.latest, currentVersionName()))
            .setPositiveButton(getString(R.string.update_download)) { _, _ ->
                openBrowser(UpdateChecker.mirrorDownloadUrl(info.downloadUrl))
            }
            .setNegativeButton(getString(R.string.update_later), null)
            .show()
    }

    private fun openBrowser(url: String) {
        if (url.isEmpty()) {
            toast(getString(R.string.update_no_url))
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast(getString(R.string.update_no_url))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingIntent(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            }
        }
        if (uris.isEmpty()) return
        doImport(uris)
    }

    private fun autoSyncIfConfigured(onDone: (() -> Unit)? = null) {
        if (StoragePaths.isFirstRun(this)) {
            onDone?.invoke()
            return
        }
        val cfg = ConfigStore.get(this)
        val syncType = cfg.optString("sync_type", "")
        val autoFetch = cfg.optBoolean("sync_auto_fetch_index", false)
        val autoSync = cfg.optBoolean("sync_auto_sync", false)
        if (syncType.isEmpty() || (!autoFetch && !autoSync)) {
            onDone?.invoke()
            return
        }
        executor.execute {
            try {
                if (autoSync) {
                    CloudSync.pull(this)
                } else if (autoFetch) {
                    CloudSync.checkSyncStatus(this)
                }
                runOnUiThread {
                    reloadData()
                    onDone?.invoke()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast(e.message ?: getString(R.string.sync_failed))
                    onDone?.invoke()
                }
            }
        }
    }

    /** 自动同步之后检测重复分组：先备份，同一轮重复只提示一次；设置页可手动处理 */
    private fun checkDuplicateCollectionsOnce() {
        if (StoragePaths.isFirstRun(this) || isFinishing || isDestroyed) return
        if (!CollectionDedupe.claimStartupCheck()) return
        val app = applicationContext
        CollectionDedupe.execute {
            var releasedByUi = false
            try {
                val alreadyPrompted = CollectionDedupe.wasPrompted(app)
                val report = try {
                    CollectionDedupe.scan(app)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "duplicate collection scan failed: $e")
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            toast(getString(R.string.dedupe_scan_failed, e.message ?: "error"))
                        }
                    }
                    return@execute
                }
                if (report.groups.isEmpty()) {
                    if (alreadyPrompted) CollectionDedupe.clearPrompted(app)
                    return@execute
                }
                if (alreadyPrompted) return@execute
                val backup = try {
                    CollectionDedupe.backup(app)
                } catch (e: Exception) {
                    releasedByUi = true
                    runOnUiThread {
                        try {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            AlertDialog.Builder(this)
                                .setTitle(R.string.dedupe_prompt_title)
                                .setMessage(getString(R.string.dedupe_backup_failed_hint, e.message ?: "error"))
                                .setPositiveButton(R.string.ok, null)
                                .show()
                            CollectionDedupe.markPrompted(app)
                        } finally {
                            CollectionDedupe.releaseStartupCheck()
                        }
                    }
                    return@execute
                }
                releasedByUi = true
                runOnUiThread {
                    try {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        AlertDialog.Builder(this)
                            .setTitle(R.string.dedupe_prompt_title)
                            .setMessage(CollectionDedupe.promptMessage(this, report, backup))
                            .setPositiveButton(R.string.dedupe_repair_now) { _, _ ->
                                repairDuplicateCollections()
                            }
                            .setNegativeButton(R.string.dedupe_repair_later, null)
                            .show()
                        CollectionDedupe.markPrompted(app)
                    } finally {
                        CollectionDedupe.releaseStartupCheck()
                    }
                }
            } finally {
                if (!releasedByUi) CollectionDedupe.releaseStartupCheck()
            }
        }
    }

    private fun repairDuplicateCollections() {
        toast(getString(R.string.dedupe_repair_running))
        val app = applicationContext
        CollectionDedupe.execute {
            try {
                val merged = CollectionDedupe.repair(app)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast(
                        if (merged > 0) getString(R.string.dedupe_repaired, merged)
                        else getString(R.string.dedupe_none)
                    )
                    reloadData()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        toast(getString(R.string.dedupe_repair_failed, e.message ?: "error"))
                    }
                }
            }
        }
    }

    private fun ensureFirstRunSetup() {
        if (StoragePaths.isFirstRun(this)) {
            setupGuideLauncher.launch(Intent(this, SetupGuideActivity::class.java))
        }
        reloadData()
    }

    private fun setupLogo() {
        val logo = findViewById<TextView>(R.id.tv_logo)
        val spannable = SpannableString("OhMyMeme")
        spannable.setSpan(
            ForegroundColorSpan(getColor(R.color.accent)),
            4, 8, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        logo.text = spannable
        // 点击 logo 回到主页：清空搜索/标签/分组过滤（对齐桌面端 logo 回主页）
        logo.setOnClickListener {
            activeTags.clear()
            activeCollectionId = null
            val search = findViewById<EditText>(R.id.et_search)
            if (search.text.isNotEmpty()) {
                search.setText("") // TextWatcher 会置空 keyword 并刷新
            }
            reloadData()
        }
    }

    private fun setupTitleButtons() {
        findViewById<View>(R.id.btn_import).setOnClickListener { showImportMenu(it) }
        findViewById<View>(R.id.btn_empty_import).setOnClickListener { showImportMenu(it) }
        findViewById<View>(R.id.btn_more).setOnClickListener { showMoreActionsMenu(it) }
        findViewById<View>(R.id.btn_settings).setOnClickListener {
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
        }
        findViewById<View>(R.id.btn_sidebar).setOnClickListener { toggleSidebar() }
        findViewById<View>(R.id.btn_sort_mode).setOnClickListener { toggleManageMode() }
    }

    private fun quickSync(isUpload: Boolean) {
        val cfg = ConfigStore.get(this)
        if (cfg.optString("sync_type", "").isEmpty()) {
            toast(getString(R.string.sync_not_configured))
            return
        }
        val showProgress = cfg.optBoolean(
            if (isUpload) "show_upload_progress" else "show_download_progress", true
        )
        val showDone = cfg.optBoolean(
            if (isUpload) "show_upload_done" else "show_download_done", true
        )
        val titleRes = if (isUpload) R.string.sync_pushing else R.string.sync_pulling
        val doneTitleRes = if (isUpload) R.string.sync_upload_done_title else R.string.sync_download_done_title

        val ui = if (showProgress) SyncProgressDialog.show(this, getString(titleRes)) else null
        val syncProgress = ui?.progress ?: CloudSync.SyncProgress()
        syncExecutor.execute {
            try {
                val result = if (isUpload) CloudSync.push(this, syncProgress)
                else CloudSync.pull(this, syncProgress)
                android.util.Log.d(TAG, "quickSync ${if (isUpload) "push" else "pull"} result=$result")
                runOnUiThread {
                    if (!isUpload) reloadData()
                    val background = ui?.inBackground ?: false
                    ui?.dismiss()
                    if (!background && showDone) {
                        SyncProgressDialog.showDone(this, getString(doneTitleRes), syncSummary(result))
                    } else {
                        toast(syncSummary(result))
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "quickSync ${if (isUpload) "push" else "pull"} failed: $e")
                runOnUiThread {
                    ui?.dismiss()
                    toast(e.message ?: getString(R.string.sync_failed))
                }
            }
        }
    }

    private fun syncSummary(r: CloudSync.SyncResult): String {
        val parts = mutableListOf<String>()
        if (r.uploaded > 0) parts.add(getString(R.string.sync_uploaded, r.uploaded))
        if (r.downloaded > 0) parts.add(getString(R.string.sync_downloaded, r.downloaded))
        if (r.skipped > 0) parts.add(getString(R.string.sync_skipped, r.skipped))
        if (r.deleted > 0) parts.add(getString(R.string.sync_deleted, r.deleted))
        if (r.removedLocal > 0) parts.add(getString(R.string.sync_removed_local, r.removedLocal))
        if (r.errors > 0) parts.add(getString(R.string.sync_errors, r.errors))
        return if (parts.isEmpty()) getString(R.string.sync_done) else parts.joinToString("，")
    }

    private fun setupSearch() {
        val search = findViewById<EditText>(R.id.et_search)
        val clear = findViewById<ImageView>(R.id.btn_search_clear)
        clear.visibility = if (search.text.isEmpty()) View.GONE else View.VISIBLE
        clear.setOnClickListener { search.text.clear() }
        search.clearFocus()
        search.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && clipboardMode == "focus" && !StoragePaths.isFirstRun(this)) {
                pasteClipboardToSearch(replace = false)
            }
        }
        search.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

                override fun afterTextChanged(s: android.text.Editable?) {
                    clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    currentKeyword = s?.toString() ?: ""
                    searchHandler.removeCallbacks(searchReload)
                    searchHandler.postDelayed(searchReload, SEARCH_DEBOUNCE_MS)
                }
            }
        )
        setupSearchFocus(search)
    }

    /** 输入法收起时清除焦点，避免光标一直闪烁 */
    private fun setupSearchFocus(search: EditText) {
        val content = findViewById<View>(android.R.id.content)
        var imeVisible = false
        content.viewTreeObserver.addOnGlobalLayoutListener {
            val visibleFrame = Rect()
            content.getWindowVisibleDisplayFrame(visibleFrame)
            val height = content.rootView.height
            if (height <= 0) return@addOnGlobalLayoutListener
            val nowVisible = height - visibleFrame.bottom > height * 0.15f
            if (imeVisible && !nowVisible && search.hasFocus()) search.clearFocus()
            imeVisible = nowVisible
        }
    }

    private fun hideKeyboardAndClearSearchFocus(search: EditText) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
    }

    private fun setupSortOrder() {
        btnSortManifest = findViewById(R.id.btn_sort_manifest)
        btnSortName = findViewById(R.id.btn_sort_name)
        sortOrder = ConfigStore.get(this).optString("sort_mode", "manifest")
            .takeIf { it in SORT_MODES } ?: "manifest"
        btnSortManifest.setOnClickListener { toggleManifestSort() }
        btnSortName.setOnClickListener { toggleNameSort() }
        updateSortOrderUi()
    }

    /** 左块 manifest 正/反向切换，右块名称 A-Z/Z-A 切换 */
    private fun toggleManifestSort() {
        sortOrder = if (sortOrder == "manifest") "manifest_desc" else "manifest"
        persistSortOrder()
    }

    private fun toggleNameSort() {
        sortOrder = if (sortOrder == "name_asc") "name_desc" else "name_asc"
        persistSortOrder()
    }

    private fun persistSortOrder() {
        ConfigStore.set(this, "sort_mode", sortOrder)
        ConfigStore.save(this)
        updateSortOrderUi()
        reloadData()
    }

    private fun updateSortOrderUi() {
        val manifestActive = sortOrder.startsWith("manifest")
        val nameActive = sortOrder.startsWith("name")
        btnSortManifest.setImageResource(
            if (sortOrder == "manifest_desc") R.drawable.ic_sort_asc else R.drawable.ic_sort_desc
        )
        btnSortManifest.contentDescription = getString(
            if (sortOrder == "manifest_desc") R.string.sort_order_manifest_desc
            else R.string.sort_order_manifest
        )
        applySortHalf(btnSortManifest, isLeft = true, active = manifestActive, desc = sortOrder == "manifest_desc")
        btnSortName.text =
            if (nameActive && sortOrder == "name_desc") getString(R.string.sort_name_za)
            else getString(R.string.sort_name_az)
        btnSortName.contentDescription = getString(
            if (nameActive && sortOrder == "name_desc") R.string.sort_order_name_desc
            else R.string.sort_order_name
        )
        applySortHalf(btnSortName, isLeft = false, active = nameActive, desc = sortOrder == "name_desc")
    }

    private fun applySortHalf(view: View, isLeft: Boolean, active: Boolean, desc: Boolean) {
        val r = 8f * resources.displayMetrics.density
        val radii = if (isLeft) floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        else floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        val bg = GradientDrawable()
        bg.setCornerRadii(radii)
        bg.setColor(
            when {
                !active -> Color.TRANSPARENT
                desc -> ContextCompat.getColor(this, R.color.primary_strong)
                else -> ContextCompat.getColor(this, R.color.accent)
            }
        )
        view.background = bg
        val contentColor = if (active) Color.WHITE else ContextCompat.getColor(this, R.color.muted)
        when (view) {
            is ImageView -> view.imageTintList = android.content.res.ColorStateList.valueOf(contentColor)
            is TextView -> view.setTextColor(contentColor)
        }
    }

    /** 当前生效的排序模式：视图标识与排序必须取自同一来源，避免配置变更后仍沿用旧锚点 */
    private fun currentSortMode(): String =
        ConfigStore.get(this).optString("sort_mode", "manifest").takeIf { it in SORT_MODES } ?: "manifest"

    /** 按给定排序模式对展示列表排序（本地+云混合行均参与） */
    private fun applySortOrder(rows: List<Meme>, collectionId: Long?, mode: String): List<Meme> {
        val nameOf = { m: Meme -> m.originalName.ifEmpty { m.filename.substringBeforeLast('.') } }
        if (mode == "name_asc" || mode == "name_desc") {
            val cmp = Comparator<Meme> { a, b -> NameSorter.compare(nameOf(a), nameOf(b)) }
            return if (mode == "name_asc") rows.sortedWith(cmp)
            else rows.sortedWith(cmp).reversed()
        }
        val order = manifestOrderSource(collectionId)
        if (order.isEmpty()) return rows
        val pos = HashMap<String, Int>()
        order.forEachIndexed { i, f -> if (f !in pos) pos[f] = i }
        val extras = rows.filter { it.filename !in pos }
        val paired = rows.filter { it.filename in pos }.sortedBy { pos[it.filename]!! }
        return if (mode == "manifest") extras + paired else paired.asReversed() + extras
    }

    /** manifest 顺序源：云端清单（分组取子树序）→ 本地默认序（对齐桌面端本地清单回退） */
    private fun manifestOrderSource(collectionId: Long?): List<String> {
        val cloud: List<String> = try {
            if (collectionId != null && collectionId > 0) {
                CloudSync.cloudCollectionOrder(this, collectionId)
            } else {
                CloudSync.manifestOrderCached(this)
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "manifest order source failed: $e")
            emptyList()
        }
        if (cloud.isNotEmpty()) return cloud
        return try {
            MemeDb.get(this).getAll(0, Int.MAX_VALUE).map { it.filename }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 顶栏云端传输进度图标（复刻桌面端 SyncStatusBadge：files→bytes→不定进度环） */
    private fun setupSyncTransfer() {
        syncTransferWrap = findViewById(R.id.sync_transfer_wrap)
        syncTransferRing = findViewById(R.id.sync_transfer_ring)
    }

    private val syncTransferPolling = object : Runnable {
        override fun run() {
            val s = CloudSync.transferState()
            if (s.active) {
                syncTransferWrap.visibility = View.VISIBLE
                when {
                    s.filesTotal > 0 -> syncTransferRing.setProgress(
                        minOf(s.filesDone.toFloat() / s.filesTotal, 0.99f)
                    )
                    s.bytesTotal > 0 -> syncTransferRing.setProgress(
                        minOf(s.bytesDone.toFloat() / s.bytesTotal, 0.99f)
                    )
                    else -> syncTransferRing.setIndeterminate()
                }
            } else {
                syncTransferWrap.visibility = View.GONE
                syncTransferRing.reset()
            }
            syncTransferHandler.postDelayed(this, 600)
        }
    }

    private fun showMigrationWait() {
        if (migrationWaitDialog != null) return
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.storage_migrate_title)
            .setMessage(R.string.storage_migrating_wait)
            .setCancelable(false)
            .create()
        migrationWaitDialog = dialog
        dialog.show()
        migrationWaitHandler.postDelayed(migrationWaitPoll, 500)
    }

    private fun dismissMigrationWait() {
        migrationWaitHandler.removeCallbacks(migrationWaitPoll)
        migrationWaitDialog?.dismiss()
        migrationWaitDialog = null
    }

    override fun onResume() {
        super.onResume()
        clipboardMode = ConfigStore.get(this).optString("clipboard_paste_mode", "off")
        pendingForegroundPaste =
            clipboardMode == "foreground" && !StoragePaths.isFirstRun(this)
        if (pendingForegroundPaste) {
            window.decorView.post { if (hasWindowFocus()) consumeForegroundPaste() }
        }
        syncTransferHandler.postDelayed(syncTransferPolling, 600)
        if (StorageMigrator.isMigrating()) showMigrationWait() else dismissMigrationWait()
    }

    override fun onStop() {
        migrationWaitHandler.removeCallbacks(migrationWaitPoll)
        migrationWaitDialog?.dismiss()
        migrationWaitDialog = null
        syncTransferHandler.removeCallbacks(syncTransferPolling)
        if (::syncTransferWrap.isInitialized) {
            syncTransferWrap.visibility = View.GONE
            syncTransferRing.reset()
        }
        super.onStop()
    }

    private fun setupBars() {
        findViewById<RecyclerView>(R.id.rv_tags).let { rv ->
            rv.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
            rv.adapter = ChipAdapter(emptyList<String>(), emptySet<String>()) { it }
        }
        findViewById<RecyclerView>(R.id.rv_sidebar).let { rv ->
            rv.layoutManager = LinearLayoutManager(this)
            rv.adapter = SidebarTreeAdapter(emptyList(), emptySet())
        }
        // 屏幕宽度变化（旋转/分屏）后重算抽屉宽度
        findViewById<View>(R.id.content_root).addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (r - l != or - ol) applySidebarWidth()
        }
        applySidebarWidth()
        findViewById<View>(R.id.sidebar_scrim).setOnClickListener { animateSidebar(false) }
    }

    private fun applySidebarWidth() {
        val total = findViewById<View>(R.id.content_root).width
        val base = if (total > 0) total else resources.displayMetrics.widthPixels
        val width = (base * SIDEBAR_WIDTH_RATIO / (1f + SIDEBAR_WIDTH_RATIO)).toInt()
        val panel = findViewById<View>(R.id.sidebar_panel)
        if (panel.layoutParams.width == width) return
        panel.layoutParams = panel.layoutParams.apply { this.width = width }
        // 动画期间宽度变化：按新宽度立即重算当前帧位移，避免沿用旧宽度坐标而跳变或停半路
        if (sidebarAnimator != null) applySidebarOffset(sidebarOffset)
    }

    private fun isLayoutRtl(): Boolean =
        resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL

    /** 收起态位移：面板在 `layout_gravity="start"` 侧，LTR 向左移出、RTL 向右移出 */
    private fun sidebarOffscreen(width: Int): Float =
        if (isLayoutRtl()) width.toFloat() else -width.toFloat()

    private fun applySidebarOffset(fraction: Float) {
        val panel = findViewById<View>(R.id.sidebar_panel)
        val scrim = findViewById<View>(R.id.sidebar_scrim)
        val f = fraction.coerceIn(0f, 1f)
        sidebarOffset = f
        panel.translationX = sidebarOffscreen(panel.layoutParams.width) * f
        scrim.alpha = 1f - f
    }

    private fun reloadBars() {
        val db = MemeDb.get(this)
        val all = db.getCollections()

        val rows = mutableListOf<SidebarRow>()
        val favoritesCount = db.count(favoriteOnly = true)
        if (favoritesCount > 0) {
            rows.add(
                SidebarRow(
                    CollectionEntry(COLLECTION_FAVORITES, getString(R.string.collection_favorites), favoritesCount),
                    0, false
                )
            )
        }
        val recentCount = db.getRecent(10000).size
        if (recentCount > 0) {
            rows.add(
                SidebarRow(
                    CollectionEntry(COLLECTION_RECENT, getString(R.string.collection_recent), recentCount),
                    0, false
                )
            )
        }
        if (ConfigStore.get(this).optBoolean("show_uncategorized", true)) {
            val uncategorizedCount = db.count(uncategorizedOnly = true)
            if (uncategorizedCount > 0) {
                rows.add(
                    SidebarRow(
                        CollectionEntry(
                            COLLECTION_UNCATEGORIZED,
                            getString(R.string.collection_uncategorized),
                            uncategorizedCount
                        ),
                        0, false
                    )
                )
            }
        }

        fun buildTree(parentId: Long?): List<CollectionNode> {
            return all
                .filter { c -> if (parentId == null) c.parentId == null || c.parentId == 0L else c.parentId == parentId }
                .map { c ->
                    val kids = buildTree(c.id)
                    CollectionNode(
                        CollectionEntry(c.id, c.name, db.count(collectionId = c.id), kids.isNotEmpty()),
                        kids
                    )
                }
        }
        val activePath = computeActivePath(all)
        fun emit(node: CollectionNode, depth: Int) {
            if (node.entry.count == 0 && node.children.isEmpty()) return
            val expanded = expandedSidebarIds.contains(node.entry.id) ||
                activeCollectionId == node.entry.id || activePath.contains(node.entry.id)
            if (expanded) expandedSidebarIds.add(node.entry.id)
            rows.add(SidebarRow(node.entry, depth, node.entry.hasChildren && expanded))
            if (node.children.isNotEmpty() && expanded) {
                node.children.forEach { emit(it, depth + 1) }
            }
        }
        buildTree(null).forEach { emit(it, 0) }

        if (activeCollectionId != null && rows.none { it.entry.id == activeCollectionId }) {
            activeCollectionId = null
        }
        val activeIds = rows.filter {
            it.entry.id == activeCollectionId || activePath.contains(it.entry.id)
        }.map { it.entry.id }.toSet()
        findViewById<RecyclerView>(R.id.rv_sidebar).adapter =
            SidebarTreeAdapter(rows, activeIds).apply {
                onItemClick = { row -> toggleSidebarRow(row) }
                onItemLongClick = { v, row -> showCollectionMenu(v, row.entry) }
                onToggleExpand = { row -> toggleSidebarExpand(row) }
            }

        val allTags = db.getAllTags()
        findViewById<RecyclerView>(R.id.rv_tags).let { rv ->
            if (allTags.isEmpty()) {
                rv.visibility = View.GONE
            } else {
                rv.visibility = View.VISIBLE
                rv.adapter = ChipAdapter(allTags, activeTags) { it }.apply {
                    onItemClick = { tag -> toggleTag(tag) }
                }
            }
        }
        sidebarBarsDirty = false
    }

    private fun toggleSidebar() = animateSidebar(!sidebarOpen)

    /**
     * 侧栏开合过渡：抽屉式纯位移 + 遮罩淡入，不改任何布局尺寸。
     * 早期版本用 layout_weight 连续插值，会让网格 RecyclerView 每帧重新测量布局
     * （3 列 ConstraintLayout 卡片 + clipToOutline + 文本测量），真机单帧超出 16ms 掉帧；
     * 改为 translationX 后网格不再重排，动画只走渲染层位移。
     */
    private fun animateSidebar(opening: Boolean) {
        val panel = findViewById<View>(R.id.sidebar_panel)
        val scrim = findViewById<View>(R.id.sidebar_scrim)
        sidebarOpen = opening
        sidebarBackCallback.isEnabled = opening
        findViewById<ImageView>(R.id.btn_sidebar)
            .setImageResource(if (opening) R.drawable.ic_close else R.drawable.ic_sidebar)
        // 收起期间记录过最近使用，展开时先补刷计数再滑动，避免滑入后看到旧值再跳一次
        if (opening && sidebarBarsDirty) reloadBars()
        applySidebarWidth()
        // 先清引用再取消：ValueAnimator.cancel() 同步回调 onAnimationEnd，
        // 若引用仍在，旧回调会通过身份检查并 finish，提前掐掉刚起的过渡
        val previousAnimator = sidebarAnimator
        sidebarAnimator = null
        previousAnimator?.cancel()
        if (opening) {
            scrim.visibility = View.VISIBLE
            panel.visibility = View.VISIBLE
        }
        val from = sidebarOffset
        val to = if (opening) 0f else 1f
        // 先摆到当前比例位置，避免面板刚可见时闪一帧展开态
        applySidebarOffset(from)
        val progress = abs(to - from)
        if (progress < 0.01f) {
            finishSidebar(opening)
            return
        }
        val animator = ValueAnimator.ofFloat(from, to)
        animator.duration = (SIDEBAR_ANIM_MS * progress).toLong().coerceIn(60L, SIDEBAR_ANIM_MS)
        animator.interpolator = SIDEBAR_INTERPOLATOR
        animator.addUpdateListener { anim -> applySidebarOffset(anim.animatedValue as Float) }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (sidebarAnimator !== animation) return
                sidebarAnimator = null
                finishSidebar(opening)
            }
        })
        sidebarAnimator = animator
        animator.start()
    }

    private fun finishSidebar(opening: Boolean) {
        val panel = findViewById<View>(R.id.sidebar_panel)
        val scrim = findViewById<View>(R.id.sidebar_scrim)
        if (opening) {
            applySidebarOffset(0f)
        } else {
            applySidebarOffset(1f)
            panel.visibility = View.GONE
            panel.translationX = 0f
            scrim.visibility = View.GONE
            scrim.alpha = 0f
        }
    }

    /** 边缘右滑打开侧栏 / 侧栏内左滑关闭（对齐桌面端侧栏条滑动手势），仅观察不拦截子视图 */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) clearSearchFocusIfOutside(ev)
        if (detectSidebarSwipe(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    /** 点击搜索框外时收起输入法并清除焦点，避免光标持续闪烁 */
    private fun clearSearchFocusIfOutside(ev: MotionEvent) {
        val search = findViewById<EditText>(R.id.et_search) ?: return
        if (!search.hasFocus()) return
        val rect = Rect()
        search.getGlobalVisibleRect(rect)
        if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
            hideKeyboardAndClearSearchFocus(search)
        }
    }

    private fun detectSidebarSwipe(ev: MotionEvent): Boolean {
        val rtl = isLayoutRtl()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val panel = findViewById<View>(R.id.sidebar_panel)
                sidebarSwipeClosing = sidebarOpen
                sidebarSwipeConsumeUp = false
                val loc = IntArray(2)
                if (sidebarSwipeClosing) {
                    panel.getLocationInWindow(loc)
                    sidebarSwipeActive = ev.x >= loc[0] && ev.x <= loc[0] + panel.width
                } else {
                    // 收起态从 start 边向内滑：LTR 左缘 / RTL 右缘
                    val root = findViewById<View>(android.R.id.content)
                    root.getLocationInWindow(loc)
                    val edge = dp(EDGE_SWIPE_START_DP)
                    sidebarSwipeActive = if (rtl) {
                        val right = loc[0] + root.width
                        ev.x >= right - edge && ev.x <= right
                    } else {
                        ev.x >= loc[0] && ev.x <= loc[0] + edge
                    }
                }
                sidebarSwipeX = ev.x
                sidebarSwipeY = ev.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> sidebarSwipeActive = false
            MotionEvent.ACTION_MOVE -> {
                if (sidebarSwipeActive) {
                    val dx = ev.x - sidebarSwipeX
                    val dy = ev.y - sidebarSwipeY
                    // 展开朝 end 边滑（LTR 右 / RTL 左），收起朝 start 边滑，方向相反
                    val openSign = if (rtl) -1f else 1f
                    val want = if (sidebarSwipeClosing) -openSign else openSign
                    if (abs(dx) >= dp(EDGE_SWIPE_DISTANCE_DP) && abs(dx) > abs(dy) && dx * want > 0) {
                        sidebarSwipeActive = false
                        sidebarSwipeConsumeUp = true
                        toggleSidebar()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                sidebarSwipeActive = false
                if (sidebarSwipeConsumeUp) {
                    sidebarSwipeConsumeUp = false
                    // 触发滑动后给子视图派发 CANCEL 收尾（清按下态、不触发 click），吞掉 UP
                    val cancel = MotionEvent.obtain(ev)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                sidebarSwipeActive = false
                sidebarSwipeConsumeUp = false
            }
        }
        return false
    }

    private fun dp(v: Int): Float = v * resources.displayMetrics.density

    private fun toggleManageMode() {
        manageMode = !manageMode
        if (manageMode) {
            sortModeEnabled = false
            selectedIds.clear()
        } else {
            selectedIds.clear()
        }
        findViewById<ImageView>(R.id.btn_sort_mode).setColorFilter(
            getColor(if (manageMode) R.color.accent else R.color.muted)
        )
        updateManageBar()
        toast(getString(if (manageMode) R.string.sort_mode_on else R.string.sort_mode_off))
        reloadData()
    }

    private fun updateManageBar() {
        val bar = findViewById<View>(R.id.manage_bar)
        if (!manageMode) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        findViewById<TextView>(R.id.tv_manage_count).text =
            getString(R.string.manage_selected_count, selectedIds.size)
        findViewById<View>(R.id.btn_manage_select_all).setOnClickListener { selectAll() }
        findViewById<View>(R.id.btn_manage_cancel).setOnClickListener {
            selectedIds.clear()
            updateManageBar()
            (findViewById<RecyclerView>(R.id.rv_memes).adapter)?.let { a ->
                a.notifyItemRangeChanged(0, a.itemCount)
            }
        }
        findViewById<View>(R.id.btn_manage_delete).setOnClickListener { batchDelete() }
        findViewById<View>(R.id.btn_manage_add_collection).setOnClickListener { batchAddToCollection() }
        findViewById<View>(R.id.btn_manage_tag).setOnClickListener { batchTag() }
    }

    private fun selectAll() {
        val adapter = findViewById<RecyclerView>(R.id.rv_memes).adapter as? MemeGridAdapter ?: return
        val all = adapter.currentIds().filter { it > 0 }
        selectedIds.clear()
        selectedIds.addAll(all)
        updateManageBar()
        adapter.notifyItemRangeChanged(0, adapter.itemCount)
    }

    private fun toggleSelect(meme: Meme, pos: Int = -1) {
        if (meme.cloud) return
        if (selectedIds.contains(meme.id)) selectedIds.remove(meme.id)
        else selectedIds.add(meme.id)
        updateManageBar()
        if (pos >= 0) {
            findViewById<RecyclerView>(R.id.rv_memes).adapter?.notifyItemChanged(pos)
        } else {
            findViewById<RecyclerView>(R.id.rv_memes).adapter?.notifyDataSetChanged()
        }
    }

    private fun batchDelete() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) {
            toast(getString(R.string.manage_delete_empty))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.manage_delete)
            .setMessage(getString(R.string.manage_batch_confirm, ids.size))
            .setPositiveButton(R.string.ok) { _, _ ->
                val adapter = findViewById<RecyclerView>(R.id.rv_memes).adapter as? MemeGridAdapter
                val memes = adapter?.itemsByIds(ids) ?: emptyList()
                executor.execute {
                    try {
                        deleteMemeFiles(memes)
                        MemeDb.get(this).deleteMemes(ids)
                        runOnUiThread {
                            toast(getString(R.string.manage_delete_done, ids.size))
                            selectedIds.clear()
                            manageMode = false
                            findViewById<ImageView>(R.id.btn_sort_mode).setColorFilter(getColor(R.color.muted))
                            updateManageBar()
                            reloadData()
                        }
                    } catch (e: Exception) {
                        runOnUiThread { toast(getString(R.string.delete_failed)) }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun batchAddToCollection() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) {
            toast(getString(R.string.manage_delete_empty))
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_add_collection, null)
        val input = view.findViewById<EditText>(R.id.et_new_collection)
        val list = view.findViewById<RecyclerView>(R.id.rv_existing_collections)
        list.layoutManager = LinearLayoutManager(this)
        executor.execute {
            val existing = MemeDb.get(this).getCollections()
                .filter { it.id > 0 }
                .map { CollectionEntry(it.id, it.name, 0) }
            runOnUiThread {
                val dialog = AlertDialog.Builder(this)
                    .setTitle(R.string.manage_add_to_collection)
                    .setView(view)
                    .setPositiveButton(R.string.create_group) { _, _ ->
                        val name = input.text.toString().trim()
                        if (name.isEmpty()) {
                            toast(getString(R.string.input_empty))
                            return@setPositiveButton
                        }
                        executor.execute {
                            val db = MemeDb.get(this)
                            val cid = db.createCollection(name)
                            ids.forEach { mid -> db.addToCollection(mid, cid) }
                            runOnUiThread {
                                toast(getString(R.string.manage_added_to_collection, ids.size, name))
                                selectedIds.clear()
                                manageMode = false
                                findViewById<ImageView>(R.id.btn_sort_mode).setColorFilter(getColor(R.color.muted))
                                updateManageBar()
                                reloadData()
                            }
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                list.adapter = ExistingCollectionAdapter(existing).apply {
                    onItemClick = { entry ->
                        dialog.dismiss()
                        executor.execute {
                            ids.forEach { mid -> MemeDb.get(this@MainActivity).addToCollection(mid, entry.id) }
                            runOnUiThread {
                                toast(getString(R.string.manage_added_to_collection, ids.size, entry.name))
                                selectedIds.clear()
                                manageMode = false
                                findViewById<ImageView>(R.id.btn_sort_mode).setColorFilter(getColor(R.color.muted))
                                updateManageBar()
                                reloadData()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun toggleSidebarRow(row: SidebarRow) {
        if (row.entry.hasChildren) expandedSidebarIds.add(row.entry.id)
        activeCollectionId = if (activeCollectionId == row.entry.id) null else row.entry.id
        reloadData()
    }

    private fun toggleSidebarExpand(row: SidebarRow) {
        val id = row.entry.id
        if (expandedSidebarIds.contains(id)) expandedSidebarIds.remove(id) else expandedSidebarIds.add(id)
        reloadData()
    }

    private fun toggleTag(tag: String) {
        if (activeTags.contains(tag)) activeTags.remove(tag) else activeTags.add(tag)
        reloadData()
    }

    private fun computeActivePath(all: List<MemeDb.Collection>): Set<Long> {
        val path = mutableSetOf<Long>()
        var cur = activeCollectionId ?: return path
        var guard = 0
        while (cur > 0 && guard++ < 16) {
            val parent = all.firstOrNull { it.id == cur }?.parentId
            if (parent == null || parent == 0L) break
            path.add(parent)
            cur = parent
        }
        return path
    }

    private fun showCollectionMenu(anchor: View, entry: CollectionEntry) {
        if (entry.id == COLLECTION_RECENT) {
            showClearRecentMenu(anchor)
            return
        }
        if (entry.id <= 0) return
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_collection, popup.menu)
        popup.menu.findItem(R.id.act_clear_recent).isVisible = false
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.act_new_subcollection -> promptCreateSubcollection(entry)
                R.id.act_rename_collection -> promptRenameCollection(entry)
                R.id.act_delete_collection -> promptDeleteCollection(entry)
            }
            true
        }
        popup.show()
    }

    private fun showClearRecentMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_collection, popup.menu)
        popup.menu.findItem(R.id.act_new_subcollection).isVisible = false
        popup.menu.findItem(R.id.act_rename_collection).isVisible = false
        popup.menu.findItem(R.id.act_delete_collection).isVisible = false
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.act_clear_recent -> promptClearRecent()
            }
            true
        }
        popup.show()
    }

    private fun promptRenameCollection(entry: CollectionEntry) {
        val input = EditText(this)
        input.setText(entry.name)
        input.hint = getString(R.string.rename_hint)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.rename_collection_dialog_title))
            .setView(input)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    toast(getString(R.string.input_empty))
                    return@setPositiveButton
                }
                executor.execute {
                    MemeDb.get(this).renameCollection(entry.id, name)
                    runOnUiThread {
                        toast(getString(R.string.collection_renamed))
                        reloadData()
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun promptDeleteCollection(entry: CollectionEntry) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ctx_delete_collection))
            .setMessage(getString(R.string.delete_collection_confirm_message, entry.name))
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                executor.execute {
                    val db = MemeDb.get(this)
                    val parentId = db.getCollections().firstOrNull { it.id == entry.id }
                        ?.parentId?.takeIf { it != 0L }
                    val members = db.search(collectionId = entry.id, offset = 0, limit = 10000)
                    for (m in members) {
                        if (parentId != null) db.addToCollection(m.id, parentId)
                    }
                    db.deleteCollection(entry.id)
                    val nextActive = if (activeCollectionId == entry.id) parentId else activeCollectionId
                    runOnUiThread {
                        activeCollectionId = nextActive
                        toast(getString(R.string.collection_deleted))
                        reloadData()
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun promptClearRecent() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.clear_recent_confirm_title))
            .setMessage(getString(R.string.clear_recent_confirm_message))
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                executor.execute {
                    MemeDb.get(this).clearRecent()
                    runOnUiThread {
                        if (activeCollectionId == COLLECTION_RECENT) activeCollectionId = null
                        toast(getString(R.string.recent_cleared))
                        reloadData()
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun promptCreateSubcollection(entry: CollectionEntry) {
        val db = MemeDb.get(this)
        if (db.getCollectionDepth(entry.id) >= 1) {
            toast(getString(R.string.subcollection_depth_limit))
            return
        }
        val input = EditText(this)
        input.hint = getString(R.string.add_collection_hint)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.new_subcollection_title))
            .setView(input)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    toast(getString(R.string.input_empty))
                    return@setPositiveButton
                }
                executor.execute {
                    MemeDb.get(this).createCollection(name, entry.id)
                    runOnUiThread {
                        toast(getString(R.string.subcollection_created))
                        reloadData()
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun promptAddToSubgroup(meme: Meme) {
        val targetCol = activeCollectionId ?: return
        if (targetCol <= 0) return
        val db = MemeDb.get(this)
        val children = db.getChildCollections(targetCol)
        val labels = mutableListOf(getString(R.string.new_subcollection_title))
        val ids = mutableListOf<Long?>(-1L)
        children.forEach { child ->
            labels.add(child.name)
            ids.add(child.id)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ctx_add_subgroup))
            .setItems(labels.toTypedArray()) { _, which ->
                val pickedId = ids[which]
                if (pickedId == -1L) {
                    promptCreateSubcollectionFor(meme, targetCol)
                } else if (pickedId != null) {
                    executor.execute {
                        MemeDb.get(this).addToCollection(meme.id, pickedId)
                        runOnUiThread {
                            toast(getString(R.string.added_to_collection, labels[which]))
                            reloadData()
                        }
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun promptCreateSubcollectionFor(meme: Meme, parentId: Long) {
        val input = EditText(this)
        input.hint = getString(R.string.add_collection_hint)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.new_subcollection_title))
            .setView(input)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    toast(getString(R.string.input_empty))
                    return@setPositiveButton
                }
                executor.execute {
                    val db = MemeDb.get(this)
                    if (db.getCollectionDepth(parentId) >= 1) {
                        runOnUiThread { toast(getString(R.string.subcollection_depth_limit)) }
                        return@execute
                    }
                    val cid = db.createCollection(name, parentId)
                    db.addToCollection(meme.id, cid)
                    runOnUiThread {
                        toast(getString(R.string.added_to_collection, name))
                        reloadData()
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    /**
     * 当前视图的身份：关键词/分组/标签/排序都参与，用于区分「数据刷新」与「换视图」。
     * 标签按 `长度:内容` 逐条拼接（netstring 风格），避免单个标签 `a, b` 与 `a`+`b` 编码后相同。
     */
    private fun viewKeyOf(keyword: String, collectionId: Long?, tags: List<String>, sortMode: String): String {
        val key = StringBuilder()
        key.append(keyword.length).append(':').append(keyword).append('|')
        key.append(collectionId ?: "none").append('|')
        tags.sorted().forEach { key.append(it.length).append(':').append(it) }
        key.append('|').append(sortMode)
        return key.toString()
    }

    private fun reloadData(anchorSkipFilename: String? = null) {
        reloadBars()
        val keyword = currentKeyword
        val collectionId = activeCollectionId
        val tags = activeTags.toList()
        val sortMode = currentSortMode()
        val viewKey = viewKeyOf(keyword, collectionId, tags, sortMode)
        // 本次刷新可能被后续刷新取代（latestReloadId），跳过项须交给接替的刷新继续生效
        val skipFilename = anchorSkipFilename ?: pendingAnchorSkipFilename
        pendingAnchorSkipFilename = skipFilename
        latestReloadId += 1
        val reloadId = latestReloadId
        executor.execute {
            val db = MemeDb.get(this)
            val memes = when {
                collectionId == COLLECTION_FAVORITES -> db.search(
                    keyword = keyword,
                    tags = tags,
                    favoriteOnly = true,
                    offset = 0,
                    limit = 10000
                )
                collectionId == COLLECTION_RECENT -> {
                    val recent = db.getRecent(10000, keyword)
                    if (tags.isEmpty()) recent
                    else recent.filter { db.memeIdsWithAllTags(tags).contains(it.id) }
                }
                collectionId == COLLECTION_UNCATEGORIZED -> db.search(
                    keyword = keyword,
                    tags = tags,
                    uncategorizedOnly = true,
                    offset = 0,
                    limit = 10000
                )
                keyword.isEmpty() && collectionId == null && tags.isEmpty() ->
                    db.getAll(limit = 10000)
                else -> db.search(
                    keyword = keyword,
                    tags = tags,
                    collectionId = collectionId,
                    offset = 0,
                    limit = 10000
                )
            }
            android.util.Log.d(TAG, "reloadData got ${memes.size} memes keywordLength=${keyword.length}")
            var display = memes
            val cloudDirect = ConfigStore.get(this).optBoolean("cloud_direct", true)
            if (cloudDirect && keyword.isEmpty() && tags.isEmpty() && collectionId == null) {
                val cloud = try {
                    CloudSync.cloudRows(this)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "cloud rows failed: $e")
                    emptyList()
                }
                if (cloud.isNotEmpty()) {
                    display = CloudSync.mergeCloudOrder(
                        memes, cloud, CloudSync.manifestOrderCached(this)
                    )
                }
            }
            val rows = applySortOrder(display, collectionId, sortMode)
            runOnUiThread {
                if (reloadId != latestReloadId) return@runOnUiThread
                // 本次是最新刷新，跳过项已消费，后续刷新不必再跳过
                pendingAnchorSkipFilename = null
                // 配置可能被恢复备份等外部路径改写，缓存值与图标随之对齐
                if (sortOrder != sortMode) {
                    sortOrder = sortMode
                    updateSortOrderUi()
                }
                findViewById<RecyclerView>(R.id.rv_memes).let { rv ->
                    // 过滤条件未变说明只是数据刷新（记录最近使用/改名/收藏等），保留滚动位置；
                    // 过滤条件变化才回到顶部。重建 adapter 会丢弃 RecyclerView 的滚动状态，必须手动复位。
                    val sameView = viewKey == renderedViewKey
                    val pinned = if (sameView) rv.scrollAnchor(skipFilename) else null
                    if ((rv.layoutManager as? GridLayoutManager)?.spanCount != 3) {
                        rv.layoutManager = GridLayoutManager(this, 3)
                    }
                    rv.setPadding(12, 12, 12, if (manageMode) 76 else 12)
                    (rv.getTag(R.id.tag_sort_helper) as? ItemTouchHelper)?.attachToRecyclerView(null)
                    rv.setTag(R.id.tag_sort_helper, null)
                    val canOrder = (manageMode || sortModeEnabled) && rows.size >= 2
                    val adapter = MemeGridAdapter(this, rows, canOrder, manageMode, selectedIds).apply {
                        onItemClick = { _, meme -> onMemeClick(meme) }
                        onSelectToggle = { meme, pos -> toggleSelect(meme, pos) }
                        onMenuClick = { anchor, meme -> showMemeMenu(anchor, meme) }
                        onDragStart = { view, meme -> startGlobalDrag(view, meme) }
                        onDragFailed = { anchor, meme -> showMemeMenu(anchor, meme) }
                    }
                    rv.adapter = adapter
                    // 同视图连续刷新时布局还没消费上一次的请求，此时按身份在新列表里重新解析，
                    // 直接沿用旧行号会把视口摆到另一张卡片上；列表为空则丢弃待恢复锚点
                    val anchor = if (adapter.itemCount > 0) {
                        pinned ?: pendingScrollAnchor?.takeIf { sameView }
                    } else null
                    if (anchor != null) {
                        rv.restoreScrollAnchor(anchor, adapter)
                        pendingScrollAnchor = anchor
                    } else {
                        // 没有可恢复的锚点（换视图、或空列表）就显式回顶部：
                        // scrollToPosition* 只是登记待处理位置，下次布局才消费，
                        // 且换 adapter 不会清掉已登记的旧位置，否则新视图会停在上一视图的锚点
                        rv.scrollToPosition(0)
                        pendingScrollAnchor = null
                    }
                    renderedViewKey = viewKey
                    val helper = ItemTouchHelper(SortCallback(adapter, collectionId))
                    adapter.onReorderStart = { holder -> helper.startDrag(holder) }
                    helper.attachToRecyclerView(rv)
                    rv.setTag(R.id.tag_sort_helper, helper)
                }
                findViewById<View>(R.id.empty_state).visibility =
                    if (rows.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    /**
     * 重建 adapter 后复位滚动用的锚点：按身份找回同一张卡片，行已被删除时退回行号，
     * 保证插入/删除后视口不移动。身份对本地行取 id，云行 id 由清单位置派生（清单增删一条就整体错位），
     * 故云行退回文件名，同名行也不会认错卡片。
     */
    private data class ScrollAnchor(val position: Int, val offset: Int, val key: String)

    /**
     * 取首屏可见行的锚点。`skipFilename` 用于最近使用视图：被点击的表情会移到第一位，
     * 拿它当锚点会得到位置 0 且负偏移无法生效（回弹到顶部），改为锚定另一张未移动的可见卡片。
     */
    private fun RecyclerView.scrollAnchor(skipFilename: String? = null): ScrollAnchor? {
        val lm = layoutManager as? GridLayoutManager ?: return null
        val grid = adapter as? MemeGridAdapter ?: return null
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return null
        var index = first
        while (index <= lm.findLastVisibleItemPosition()) {
            val item = grid.itemAt(index)
            if (item != null && item.filename != skipFilename) {
                val view = lm.findViewByPosition(index) ?: return null
                return ScrollAnchor(index, view.top - paddingTop, grid.anchorKeyOf(item))
            }
            index++
        }
        // 可见范围内只剩被跳过的那一行：退回行号锚点
        val view = lm.findViewByPosition(first) ?: return null
        return ScrollAnchor(first, view.top - paddingTop, "")
    }

    private fun RecyclerView.restoreScrollAnchor(anchor: ScrollAnchor, adapter: MemeGridAdapter) {
        if (adapter.itemCount <= 0) return
        val lm = layoutManager as? GridLayoutManager ?: return
        val byKey = if (anchor.key.isNotEmpty()) adapter.positionOfAnchorKey(anchor.key) else -1
        val pos = if (byKey >= 0) byKey else anchor.position.coerceIn(0, adapter.itemCount - 1)
        lm.scrollToPositionWithOffset(pos, anchor.offset)
    }

    private fun showMemeMenu(anchor: View, meme: Meme) {
        if (meme.cloud) return
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_meme, popup.menu)
        val favorited = MemeDb.get(this).isFavorite(meme.id)
        popup.menu.findItem(R.id.act_favorite).setTitle(
            if (favorited) getString(R.string.ctx_unfavorite) else getString(R.string.ctx_favorite)
        )
        popup.menu.findItem(R.id.act_add_subgroup).isVisible =
            activeCollectionId != null && activeCollectionId!! > 0
        popup.menu.findItem(R.id.act_remove_collection).isVisible =
            activeCollectionId != null && activeCollectionId!! > 0
        popup.menu.findItem(R.id.act_remove_recent).isVisible =
            activeCollectionId == COLLECTION_RECENT
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.act_rename -> promptRename(meme)
                R.id.act_favorite -> toggleFavorite(meme)
                R.id.act_tag -> promptEditTags(meme)
                R.id.act_add_collection -> promptAddCollection(meme)
                R.id.act_add_subgroup -> promptAddToSubgroup(meme)
                R.id.act_remove_collection -> removeFromCollection(meme)
                R.id.act_remove_recent -> removeFromRecent(meme)
                R.id.act_delete -> confirmDelete(meme)
            }
            true
        }
        popup.show()
    }

    private fun promptRename(meme: Meme) {
        val input = EditText(this)
        input.setText(meme.originalName)
        input.hint = getString(R.string.rename_hint)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.rename_dialog_title))
            .setView(input)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    toast(getString(R.string.input_empty))
                    return@setPositiveButton
                }
                executor.execute {
                    MemeDb.get(this).updateMeme(meme.id, mapOf("original_name" to name))
                    runOnUiThread {
                        toast(getString(R.string.renamed))
                        reloadData()
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun toggleFavorite(meme: Meme) {
        executor.execute {
            val db = MemeDb.get(this)
            val nowFavorite = db.toggleFavorite(meme.id)
            val favEmpty = activeCollectionId == COLLECTION_FAVORITES && db.count(favoriteOnly = true) == 0
            runOnUiThread {
                if (favEmpty) activeCollectionId = null
                toast(getString(if (nowFavorite) R.string.favorited else R.string.unfavorited))
                reloadData()
            }
        }
    }

    /** 批量打标签：追加所选标签到每个已选表情（不覆盖原有标签） */
    private fun batchTag() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) {
            toast(getString(R.string.manage_delete_empty))
            return
        }
        promptEditTagsInternal(ids, replace = false)
    }

    private fun promptEditTags(meme: Meme) = promptEditTagsInternal(listOf(meme.id), replace = true)

    private fun promptEditTagsInternal(ids: List<Long>, replace: Boolean) {
        val view = layoutInflater.inflate(R.layout.dialog_tag_editor, null)
        val input = view.findViewById<EditText>(R.id.et_tag_input)
        val list = view.findViewById<RecyclerView>(R.id.rv_tag_list)
        list.layoutManager = LinearLayoutManager(this)
        val selected = mutableSetOf<String>()
        var allTags = listOf<String>()
        fun bind() {
            val q = input.text.toString().trim()
            val filtered = allTags.filter { q.isEmpty() || it.contains(q, ignoreCase = true) }
            list.adapter = TagChoiceAdapter(filtered, selected).apply {
                onItemClick = { tag ->
                    if (selected.contains(tag)) selected.remove(tag) else selected.add(tag)
                    bind()
                }
            }
            view.findViewById<TextView>(R.id.tv_tag_empty).visibility =
                if (filtered.isEmpty()) View.VISIBLE else View.GONE
            val selText = view.findViewById<TextView>(R.id.tv_tag_selected)
            selText.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
            selText.text = getString(R.string.tag_selected_label) + selected.sorted().joinToString("、")
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(s: Editable?) {
                bind()
            }
        })
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT) {
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) {
                    selected.add(v)
                    input.setText("")
                }
                true
            } else {
                false
            }
        }
        executor.execute {
            val db = MemeDb.get(this)
            if (replace && ids.size == 1) selected.addAll(db.getMemeTags(ids[0]))
            allTags = db.getAllTags()
            runOnUiThread {
                bind()
                val title: CharSequence = if (replace) getString(R.string.tag_editor_title)
                else getString(R.string.tag_editor_title_batch, ids.size)
                AlertDialog.Builder(this)
                    .setTitle(title)
                    .setView(view)
                    .setPositiveButton(R.string.ok) { _, _ ->
                        val picked = selected.toList()
                        executor.execute {
                            val d = MemeDb.get(this)
                            if (replace) {
                                d.setMemeTags(ids[0], picked)
                            } else {
                                ids.forEach { mid ->
                                    d.setMemeTags(mid, (d.getMemeTags(mid) + picked).distinct())
                                }
                            }
                            runOnUiThread {
                                toast(
                                    if (replace) getString(R.string.tags_saved)
                                    else getString(R.string.tags_saved_batch, ids.size)
                                )
                                if (!replace) {
                                    selectedIds.clear()
                                    manageMode = false
                                    findViewById<ImageView>(R.id.btn_sort_mode)
                                        .setColorFilter(getColor(R.color.muted))
                                    updateManageBar()
                                }
                                reloadData()
                            }
                        }
                    }
                    .setNegativeButton(getString(R.string.cancel), null)
                    .show()
            }
        }
    }

    private fun removeFromCollection(meme: Meme) {
        val cid = activeCollectionId ?: return
        if (cid <= 0) return
        executor.execute {
            val db = MemeDb.get(this)
            db.removeFromCollection(meme.id, cid)
            val parentId = db.getCollections().firstOrNull { it.id == cid }
                ?.parentId?.takeIf { it != 0L }
            if (parentId != null) db.addToCollection(meme.id, parentId)
            val empty = db.count(collectionId = cid) == 0
            if (empty) db.deleteCollection(cid)
            val nextActive = if (empty) parentId else cid
            runOnUiThread {
                activeCollectionId = nextActive
                toast(getString(R.string.removed_from_collection))
                reloadData()
            }
        }
    }

    private fun promptAddCollection(meme: Meme) {
        val view = layoutInflater.inflate(R.layout.dialog_add_collection, null)
        val input = view.findViewById<EditText>(R.id.et_new_collection)
        val list = view.findViewById<RecyclerView>(R.id.rv_existing_collections)
        list.layoutManager = LinearLayoutManager(this)
        executor.execute {
            val existing = MemeDb.get(this).getCollections()
                .filter { it.id > 0 }
                .map { CollectionEntry(it.id, it.name, 0) }
            runOnUiThread {
                val dialog = AlertDialog.Builder(this)
                    .setTitle(R.string.add_collection_dialog_title)
                    .setView(view)
                    .setPositiveButton(getString(R.string.create_group)) { _, _ ->
                        val name = input.text.toString().trim()
                        if (name.isEmpty()) {
                            toast(getString(R.string.input_empty))
                            return@setPositiveButton
                        }
                        executor.execute {
                            val db = MemeDb.get(this)
                            val cid = db.createCollection(name)
                            db.addToCollection(meme.id, cid)
                            runOnUiThread {
                                toast(getString(R.string.added_to_collection, name))
                                reloadData()
                            }
                        }
                    }
                    .setNegativeButton(getString(R.string.cancel), null)
                    .show()
                list.adapter = ExistingCollectionAdapter(existing).apply {
                    onItemClick = { entry ->
                        dialog.dismiss()
                        executor.execute {
                            MemeDb.get(this@MainActivity).addToCollection(meme.id, entry.id)
                            runOnUiThread {
                                toast(getString(R.string.added_to_collection, entry.name))
                                reloadData()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun onMemeClick(meme: Meme) {
        if (meme.cloud) {
            downloadCloudMeme(meme)
            return
        }
        recordUse(meme)
        shareMeme(meme)
    }

    /** 云卡片点击：后台下载校验入库后刷新网格并自动分享 */
    private fun downloadCloudMeme(meme: Meme) {
        toast(getString(R.string.cloud_downloading))
        currentGridAdapter()?.setDownloading(meme.id, true)
        syncExecutor.execute {
            val r = CloudSync.downloadCloudMeme(this, meme.filename)
            runOnUiThread {
                val finishOk: () -> Unit = {
                    reloadData()
                    r.meme?.let {
                        recordUse(it)
                        shareMeme(it)
                    }
                }
                when (r.status) {
                    "ok" -> {
                        toast(getString(R.string.cloud_downloaded))
                        val grid = currentGridAdapter()
                        if (grid != null) grid.wipeDownloadingMask(meme.id, finishOk) else finishOk()
                    }
                    else -> {
                        currentGridAdapter()?.setDownloading(meme.id, false)
                        when (r.status) {
                            "disabled" -> toast(getString(R.string.cloud_disabled))
                            "no_sync" -> toast(getString(R.string.cloud_no_sync))
                            "not_found" -> toast(getString(R.string.cloud_not_found))
                            "busy" -> toast(getString(R.string.cloud_busy))
                            "sha_mismatch" -> toast(getString(R.string.cloud_sha_mismatch))
                            "too_large" -> toast(getString(R.string.cloud_too_large))
                            "invalid_image" -> toast(getString(R.string.cloud_invalid_image))
                            else -> toast(getString(R.string.cloud_download_failed))
                        }
                    }
                }
            }
        }
    }

    private fun currentGridAdapter(): MemeGridAdapter? =
        findViewById<RecyclerView>(R.id.rv_memes).adapter as? MemeGridAdapter

    private fun shareMeme(meme: Meme) {
        executor.execute {
            val file = Thumbnailer.findMemeFile(this, meme.filename)
            if (file == null) {
                runOnUiThread { toast(getString(R.string.share_file_missing)) }
                return@execute
            }
            try {
                val processed = MemeCopyProcessor.process(this, file)
                val cache = cacheDir
                val shareFile = if (processed != null) {
                    processed.file
                } else {
                    File(cache, "share_${meme.id}_${file.name}").also { file.copyTo(it) }
                }
                val mime = processed?.mimeType ?: meme.mimeType.ifEmpty { "image/*" }
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", shareFile)
                runOnUiThread {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(share, getString(R.string.share_title)))
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "share failed for ${meme.filename}: $e")
                runOnUiThread { toast(getString(R.string.share_failed)) }
            }
        }
    }

    private fun recordUse(meme: Meme) {
        if (!ConfigStore.get(this).optBoolean("record_recent_use", true)) return
        executor.execute {
            MemeDb.get(this).recordUse(meme.id)
            val recentEmpty = MemeDb.get(this).getRecent(1).isEmpty()
            runOnUiThread {
                // 落库期间用户可能已切到最近使用视图、或展开侧栏，判断须在回调里现取
                val inRecentView = activeCollectionId == COLLECTION_RECENT
                if (inRecentView && recentEmpty) activeCollectionId = null
                val sidebarVisible = findViewById<RecyclerView>(R.id.rv_sidebar)?.isShown == true
                when {
                    // 只有依赖最近使用的视图才需要重建网格（顺序/内容会变），
                    // 其余视图点卡片后不刷新，避免重建 adapter 打断滚动、闪缩略图、延迟分享面板。
                    // 被点击的表情会移到最近使用首位，锚点须跳过它，改用其它未移动的可见卡片
                    inRecentView -> reloadData(anchorSkipFilename = meme.filename)
                    sidebarVisible -> reloadBars()
                    // 侧栏收起时看不到计数：记脏，展开时再补刷新
                    else -> sidebarBarsDirty = true
                }
            }
        }
    }

    private fun removeFromRecent(meme: Meme) {
        executor.execute {
            val db = MemeDb.get(this)
            db.removeFromRecent(meme.id)
            val recentEmpty = activeCollectionId == COLLECTION_RECENT && db.getRecent(1).isEmpty()
            runOnUiThread {
                if (recentEmpty) activeCollectionId = null
                toast(getString(R.string.removed_from_recent))
                reloadData()
            }
        }
    }

    private fun confirmDelete(meme: Meme) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete_confirm_title))
            .setMessage(getString(R.string.delete_confirm_message, meme.originalName.ifEmpty { meme.filename }))
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                executor.execute {
                    try {
                        deleteMemeFiles(meme)
                        MemeDb.get(this).deleteMeme(meme.id)
                        runOnUiThread {
                            toast(getString(R.string.deleted))
                            reloadData()
                        }
                    } catch (e: Exception) {
                        runOnUiThread { toast(getString(R.string.delete_failed)) }
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun deleteMemeFiles(meme: Meme) = deleteMemeFiles(listOf(meme))

    private fun deleteMemeFiles(memes: List<Meme>) {
        if (memes.isEmpty()) return
        memes.forEach {
            Thumbnailer.findMemeFile(this, it.filename)?.delete()
            ThumbLoader.invalidate(it)
        }
        // 已删除的本地行可能仍在云端清单里（云行会重新出现），保留其哈希缩略图
        val keepHashes = memes.mapNotNull { m ->
            m.fileHash.takeIf { it.isNotEmpty() && CloudSync.isCloudReferenced(this, it) }
        }.toSet()
        Thumbnailer.deleteThumbs(this, memes, keepHashes)
    }

    private fun pickImages() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        importLauncher.launch(intent)
    }

    private fun showImportMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_import, popup.menu)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.act_import_files -> pickImages()
                R.id.act_import_album -> pickAlbumImages()
                R.id.act_import_qq -> startQqImport()
            }
            true
        }
        popup.show()
    }

    private fun showMoreActionsMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_more_actions, popup.menu)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.act_sync_push -> quickSync(isUpload = true)
                R.id.act_sync_pull -> quickSync(isUpload = false)
            }
            true
        }
        popup.show()
    }

    /** 相册式跨应用拖拽：长按卡片直接拖入聊天软件，SAF 模式先物化到 cacheDir 再经 FileProvider 暴露 */
    private fun startGlobalDrag(itemView: View, meme: Meme) {
        executor.execute {
            val file = materializeDragFile(meme)
            runOnUiThread {
                if (file == null) {
                    toast(getString(R.string.drag_file_missing))
                    return@runOnUiThread
                }
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                val label = meme.originalName.ifEmpty { meme.filename.substringBeforeLast('.') }
                val data = ClipData.newUri(contentResolver, label, uri)
                val shadow = itemView.findViewById<View>(R.id.img_meme) ?: itemView
                itemView.startDragAndDrop(
                    data,
                    View.DragShadowBuilder(shadow),
                    meme,
                    View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
                )
                recordUse(meme)
            }
        }
    }

    /** 拖拽源文件物化：真实路径/SAF 统一复制到内部 cacheDir，保证 FileProvider 路径一致 */
    private fun materializeDragFile(meme: Meme): File? {
        return try {
            val stor = Thumbnailer.findMemeFile(this, meme.filename) ?: return null
            val ext = meme.filename.substringAfterLast('.', "img")
            val tmp = File(cacheDir, "drag_${meme.id}_${System.nanoTime()}.$ext")
            stor.copyTo(tmp)
            tmp
        } catch (e: Exception) {
            android.util.Log.w(TAG, "materializeDragFile failed: $e")
            null
        }
    }

    private fun pickAlbumImages() {
        if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        } else {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            galleryLauncher.launch(intent)
        }
    }

    /** 下拉刷新：复用缓存扫描 + 网格重载；扫描结束回主线程收起指示器 */
    private fun setupSwipeRefresh() {
        val swipe = findViewById<SwipeRefreshLayout>(R.id.swipe_refresh)
        swipe.setColorSchemeResources(R.color.accent, R.color.primary_strong)
        swipe.setProgressBackgroundColorSchemeResource(R.color.surface)
        swipe.setOnRefreshListener { rescanCache(pullRefresh = true) }
    }

    private fun rescanCache(pullRefresh: Boolean = false) {
        executor.execute {
            val added = try {
                CacheScanner.scan(this).also { Thumbnailer.clearMissing() }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "rescanCache failed: $e")
                0
            }
            runOnUiThread {
                if (pullRefresh) {
                    findViewById<SwipeRefreshLayout>(R.id.swipe_refresh).isRefreshing = false
                }
                toast(getString(R.string.scan_done, added))
                reloadData()
            }
        }
    }

    private fun handlePickResult(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        if (data.clipData != null) {
            for (i in 0 until data.clipData!!.itemCount) {
                data.clipData!!.getItemAt(i).uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        doImport(uris)
    }

    private fun doImport(uris: List<Uri>) {
        executor.execute {
            val result = MemeImporter.importUris(this, uris)
            Thumbnailer.clearMissing()
            runOnUiThread {
                var msg = getString(R.string.import_done, result.imported)
                if (result.rejected > 0) msg += getString(R.string.import_rejected, result.rejected)
                if (result.errors.isNotEmpty()) msg += getString(R.string.import_errors, result.errors.size)
                toast(msg)
                reloadData()
            }
        }
    }

    /** 从手机QQ缓存导入：Shizuku 可用性 → 授权三态 → 扫描 → 多选弹窗（导入/转存） */
    private fun startQqImport() {
        if (!ShizukuBridge.available()) {
            toast(getString(R.string.qq_not_available))
            return
        }
        if (!ShizukuBridge.hasPermission()) {
            try {
                ShizukuBridge.requestPermission(ShizukuBridge.PERMISSION_REQUEST_CODE)
            } catch (e: Throwable) {
                android.util.Log.w(TAG, "requestPermission failed: $e")
                toast(getString(R.string.qq_permission_denied))
            }
            return
        }
        beginQqScan()
    }

    private fun beginQqScan() {
        toast(getString(R.string.qq_scanning))
        executor.execute {
            val entries = try {
                QqCacheImporter.scan()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "qq cache scan failed: $e")
                emptyList()
            }
            runOnUiThread {
                if (entries.isEmpty()) {
                    toast(getString(R.string.qq_import_empty))
                } else {
                    showQqPickDialog(entries)
                }
            }
        }
    }

    private fun showQqPickDialog(entries: List<QqCacheImporter.Entry>) {
        val view = layoutInflater.inflate(R.layout.dialog_qq_import, null)
        val listDirs = view.findViewById<ListView>(R.id.qq_dirs)
        val listFiles = view.findViewById<ListView>(R.id.qq_files)
        val search = view.findViewById<EditText>(R.id.qq_search)
        val selCount = view.findViewById<TextView>(R.id.qq_sel_count)
        val selAll = view.findViewById<TextView>(R.id.qq_sel_all)

        val grouped = linkedMapOf<String, MutableList<QqCacheImporter.Entry>>()
        for (e in entries) grouped.getOrPut(QqCacheImporter.dirLabel(e)) { mutableListOf() }.add(e)
        val dirNames = grouped.keys.toList()
        val checked = HashSet<String>()
        var currentDir = dirNames.first()
        var query = ""
        var fileItems: List<QqCacheImporter.Entry> = emptyList()

        val dirAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_activated_1, mutableListOf<String>())
        val fileAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, mutableListOf<String>())
        listDirs.adapter = dirAdapter
        listFiles.adapter = fileAdapter

        fun updateCounters() {
            selCount.text = getString(R.string.qq_sel_count, checked.size)
            selAll.text =
                if (checked.size < entries.size) getString(R.string.qq_select_all)
                else getString(R.string.qq_clear_sel)
            dirAdapter.clear()
            dirAdapter.addAll(dirNames.map { dir ->
                val list = grouped[dir].orEmpty()
                val n = list.count { it.path in checked }
                if (n > 0) "$dir（$n/${list.size}）" else "$dir（${list.size}）"
            })
            dirAdapter.notifyDataSetChanged()
        }

        fun renderFiles() {
            fileItems = if (query.isEmpty()) {
                grouped[currentDir].orEmpty()
            } else {
                entries.filter { it.path.substringAfterLast('/').contains(query, ignoreCase = true) }
            }
            fileAdapter.clear()
            fileAdapter.addAll(fileItems.map {
                if (query.isEmpty()) QqCacheImporter.fileNameLabel(it)
                else QqCacheImporter.displayLabel(it)
            })
            fileAdapter.notifyDataSetChanged()
            listFiles.clearChoices()
            fileItems.forEachIndexed { i, e -> if (e.path in checked) listFiles.setItemChecked(i, true) }
            updateCounters()
        }

        listDirs.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            currentDir = dirNames[pos]
            renderFiles()
        }
        listFiles.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            val e = fileItems.getOrNull(pos)
            if (e != null) {
                if (listFiles.isItemChecked(pos)) checked.add(e.path) else checked.remove(e.path)
                updateCounters()
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                renderFiles()
            }
        })
        selAll.setOnClickListener {
            if (checked.size < entries.size) {
                checked.clear()
                entries.forEach { checked.add(it.path) }
            } else {
                checked.clear()
            }
            renderFiles()
        }

        updateCounters()
        listDirs.setItemChecked(0, true)
        renderFiles()

        AlertDialog.Builder(this)
            .setTitle(R.string.qq_import_title)
            .setView(view)
            .setPositiveButton(getString(R.string.qq_import_confirm)) { _, _ ->
                val picked = entries.filter { it.path in checked }
                if (picked.isEmpty()) toast(getString(R.string.qq_select_none))
                else runQqImport(picked)
            }
            .setNeutralButton(getString(R.string.qq_export_to)) { _, _ ->
                val picked = entries.filter { it.path in checked }
                if (picked.isEmpty()) toast(getString(R.string.qq_select_none))
                else launchQqExport(picked)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun runQqImport(entries: List<QqCacheImporter.Entry>) {
        val ui = SyncProgressDialog.show(this, getString(R.string.qq_import_running))
        syncExecutor.execute {
            val result = try {
                QqCacheImporter.importSelected(this, entries) { bytes, name ->
                    ui.progress.report(bytes, name)
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "qq import failed: $e")
                runOnUiThread {
                    ui.dismiss()
                    toast(getString(R.string.qq_import_failed))
                }
                return@execute
            }
            runOnUiThread {
                ui.dismiss()
                var msg = getString(R.string.import_done, result.imported)
                if (result.rejected > 0) msg += getString(R.string.import_rejected, result.rejected)
                if (result.errors.isNotEmpty()) msg += getString(R.string.import_errors, result.errors.size)
                toast(msg)
                reloadData()
            }
        }
    }

    /** 转存到…：每次经系统目录选择器让用户指定转存位置，选定后写入所选目录 */
    private fun launchQqExport(entries: List<QqCacheImporter.Entry>) {
        qqExportEntries = entries
        try {
            qqExportTreeLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
        } catch (e: Exception) {
            qqExportEntries = emptyList()
            android.util.Log.w(TAG, "open tree picker failed: $e")
            toast(getString(R.string.qq_export_pick_failed))
        }
    }

    private fun runQqExport(treeUri: Uri, entries: List<QqCacheImporter.Entry>) {
        val ui = SyncProgressDialog.show(this, getString(R.string.qq_export_running))
        syncExecutor.execute {
            val counts = try {
                QqCacheImporter.exportSelected(this, treeUri, entries) { bytes, name ->
                    ui.progress.report(bytes, name)
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "qq export failed: $e")
                runOnUiThread {
                    ui.dismiss()
                    toast(getString(R.string.qq_export_failed, entries.size))
                }
                return@execute
            }
            runOnUiThread {
                ui.dismiss()
                var msg = getString(R.string.qq_export_done, counts.first)
                if (counts.second > 0) msg += getString(R.string.import_errors, counts.second)
                toast(msg)
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private inner class ExistingCollectionAdapter(
        private val items: List<CollectionEntry>
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        var onItemClick: ((CollectionEntry) -> Unit)? = null

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_add_collection_row, parent, false)
            return object : RecyclerView.ViewHolder(view) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val entry = items[position]
            holder.itemView.findViewById<TextView>(R.id.tv_existing_collection_name).text = entry.name
            holder.itemView.setOnClickListener { onItemClick?.invoke(entry) }
        }

        override fun getItemCount() = items.size
    }

    private inner class TagChoiceAdapter(
        private val tags: List<String>,
        private val selected: Set<String>
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        var onItemClick: ((String) -> Unit)? = null

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_tag_check, parent, false)
            return object : RecyclerView.ViewHolder(view) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val tag = tags[position]
            val tv = holder.itemView.findViewById<TextView>(R.id.tv_tag_check)
            val active = selected.contains(tag)
            tv.text = tag
            tv.setBackgroundResource(
                if (active) R.drawable.bg_collection_chip_active else R.drawable.bg_collection_chip
            )
            tv.setTextColor(
                holder.itemView.context.getColor(if (active) R.color.accent else R.color.fg_secondary)
            )
            holder.itemView.setOnClickListener { onItemClick?.invoke(tag) }
        }

        override fun getItemCount() = tags.size
    }

    private inner class SortCallback(
        private val adapter: MemeGridAdapter,
        private val collectionId: Long?
    ) : ItemTouchHelper.Callback() {

        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder
        ): Int = makeMovementFlags(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        )

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder
        ): Boolean {
            adapter.move(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

        override fun isLongPressDragEnabled() = false

        override fun clearView(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder
        ) {
            super.clearView(recyclerView, viewHolder)
            val ids = adapter.currentIds().filter { it > 0 }
            if (ids.isEmpty()) return
            executor.execute {
                if (collectionId != null && collectionId > 0) {
                    MemeDb.get(this@MainActivity).reorderCollectionMembers(collectionId, ids)
                } else {
                    MemeDb.get(this@MainActivity).reorderMemes(ids)
                }
            }
        }
    }
}
