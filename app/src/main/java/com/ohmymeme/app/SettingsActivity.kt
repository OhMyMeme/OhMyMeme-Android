package com.ohmymeme.app

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.switchmaterial.SwitchMaterial
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

class SettingsActivity : AppCompatActivity() {

    private val TAG = "OhMyMeme/SettingsActivity"
    private var suppressManifestGuard = false
    private var usbPending = false
    private var dedupeBusy = false
    private var restoreBusy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        setupTitle()
        setupBack()
        setupSpinners()
        setupVersion()
        loadConfig()
        setupThumbnailQuality()
        setupManifestGuards()
        setupButtons()
        setupExportLogs()
        setupBackup()
        setupDedupe()
        setupStorage()
        setupLan()
        setupQuickSettings()
        setupOverlay()
    }

    override fun onResume() {
        super.onResume()
        if (usbPending) {
            usbPending = false
            connectUsb()
        }
        refreshOverlayStatus()
    }

    private fun setupTitle() {
        val logo = findViewById<TextView>(R.id.tv_settings_logo)
        val spannable = SpannableString(getString(R.string.settings_title))
        spannable.setSpan(
            ForegroundColorSpan(getColor(R.color.accent)),
            4, 8, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        logo.text = spannable
    }

    private fun setupBack() {
        findViewById<View>(R.id.btn_back).setOnClickListener { finishWithResult() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finishWithResult()
            }
        })
    }

    private fun finishWithResult() {
        if (dedupeBusy || restoreBusy) {
            toast(getString(R.string.operation_running))
            return
        }
        setResult(RESULT_OK)
        finish()
    }

    override fun onDestroy() {
        lanConnection?.close()
        lanConnection = null
        super.onDestroy()
    }

    private fun setupSpinners() {
        val copyAdapter = ArrayAdapter.createFromResource(
            this, R.array.copy_mode_options, android.R.layout.simple_spinner_dropdown_item
        )
        findViewById<Spinner>(R.id.sp_copy_mode).let {
            it.adapter = copyAdapter
            it.setSelection(4)
        }

        val clipboardAdapter = ArrayAdapter.createFromResource(
            this, R.array.clipboard_mode_options, android.R.layout.simple_spinner_dropdown_item
        )
        findViewById<Spinner>(R.id.sp_clipboard_mode).adapter = clipboardAdapter

        val syncAdapter = ArrayAdapter.createFromResource(
            this, R.array.sync_type_options, android.R.layout.simple_spinner_dropdown_item
        )
        findViewById<Spinner>(R.id.sp_sync_type).apply {
            adapter = syncAdapter
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    toggleSyncType(position)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        val addrAdapter = ArrayAdapter.createFromResource(
            this, R.array.s3_addressing_options, android.R.layout.simple_spinner_dropdown_item
        )
        findViewById<Spinner>(R.id.sp_s3_addressing).adapter = addrAdapter

        val sigAdapter = ArrayAdapter.createFromResource(
            this, R.array.s3_signature_options, android.R.layout.simple_spinner_dropdown_item
        )
        findViewById<Spinner>(R.id.sp_s3_signature).adapter = sigAdapter
    }

    private fun toggleSyncType(position: Int) {
        val selected = position - 1
        val groups = listOf(
            findViewById<View>(R.id.group_ftp),
            findViewById<View>(R.id.group_s3),
            findViewById<View>(R.id.group_r2),
            findViewById<View>(R.id.group_webdav)
        )
        groups.forEach { it.visibility = View.GONE }
        findViewById<View>(R.id.sync_options).visibility =
            if (selected >= 0) View.VISIBLE else View.GONE
        findViewById<View>(R.id.sync_buttons).visibility =
            if (selected >= 0) View.VISIBLE else View.GONE
        if (selected >= 0) groups[selected].visibility = View.VISIBLE
    }

    private val syncTypes = listOf("", "ftp", "s3", "r2", "webdav")
    private val clipboardModes = listOf("off", "foreground", "focus")

    private fun syncTypePosition(type: String): Int {
        val idx = syncTypes.indexOf(type)
        return if (idx >= 0) idx else 0
    }

    private fun clipboardModePosition(mode: String): Int {
        val idx = clipboardModes.indexOf(mode)
        return if (idx >= 0) idx else 0
    }

    private fun setupVersion() {
        findViewById<TextView>(R.id.tv_version).text =
            getString(R.string.current_version, currentVersionName())
    }

    private fun currentVersionName(): String {
        val versionName = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L)).versionName
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionName
            }
        } catch (e: Exception) {
            null
        }
        return versionName ?: "1.0"
    }

    private fun loadConfig() {
        val cfg = ConfigStore.get(this)
        findViewById<Spinner>(R.id.sp_clipboard_mode).setSelection(
            clipboardModePosition(cfg.optString("clipboard_paste_mode", "off"))
        )
        findViewById<SwitchMaterial>(R.id.sw_gif).isChecked = cfg.optBoolean("auto_play_gif", true)
        val quality = Thumbnailer.clampQuality(
            cfg.optInt("thumbnail_quality", Thumbnailer.DEFAULT_QUALITY)
        )
        findViewById<SeekBar>(R.id.sb_thumb_quality).progress = quality
        findViewById<TextView>(R.id.tv_thumb_quality).text =
            getString(R.string.thumbnail_quality_value, quality)
        findViewById<SwitchMaterial>(R.id.sw_uncategorized).isChecked =
            cfg.optBoolean("show_uncategorized", true)
        findViewById<SwitchMaterial>(R.id.sw_record_recent).isChecked =
            cfg.optBoolean("record_recent_use", true)
        findViewById<SwitchMaterial>(R.id.sw_hide_gallery).isChecked =
            cfg.optBoolean("hide_from_gallery", true)
        findViewById<Spinner>(R.id.sp_s3_addressing).setSelection(
            if (cfg.optString("s3_addressing_style", "virtual") == "path") 1 else 0
        )
        findViewById<Spinner>(R.id.sp_s3_signature).setSelection(
            if (cfg.optString("s3_signature_version", "s3") == "s3v4") 1 else 0
        )
        findViewById<Spinner>(R.id.sp_copy_mode).setSelection(cfg.optInt("copy_resize_mode", 4))
        findViewById<SwitchMaterial>(R.id.sw_copy_avoid_webp).isChecked =
            cfg.optBoolean("copy_avoid_webp", false)
        findViewById<Spinner>(R.id.sp_sync_type).setSelection(syncTypePosition(cfg.optString("sync_type", "")))
        findViewById<SwitchMaterial>(R.id.sw_cloud_direct).isChecked =
            cfg.optBoolean("cloud_direct", true)
        findViewById<SwitchMaterial>(R.id.sw_cloud_thumb_push).isChecked =
            cfg.optBoolean("cloud_thumb_auto_push", true)
        findViewById<SwitchMaterial>(R.id.sw_cloud_thumb_mobile_data).isChecked =
            cfg.optBoolean("cloud_thumb_mobile_data", false)
        findViewById<SwitchMaterial>(R.id.sw_sync_fetch).isChecked =
            cfg.optBoolean("sync_auto_fetch_index", false)
        findViewById<SwitchMaterial>(R.id.sw_sync_auto).isChecked =
            cfg.optBoolean("sync_auto_sync", false)
        findViewById<SwitchMaterial>(R.id.sw_manifest_tags).isChecked =
            cfg.optBoolean("manifest_include_tags", true)
        findViewById<SwitchMaterial>(R.id.sw_manifest_favorites).isChecked =
            cfg.optBoolean("manifest_include_favorites", true)
        findViewById<SwitchMaterial>(R.id.sw_manifest_collections).isChecked =
            cfg.optBoolean("manifest_include_collections", true)
        findViewById<SwitchMaterial>(R.id.sw_delete_remote).isChecked =
            cfg.optBoolean("sync_delete_remote", false)
        findViewById<SwitchMaterial>(R.id.sw_remove_local).isChecked =
            cfg.optBoolean("sync_remove_local", false)
        findViewById<SwitchMaterial>(R.id.sw_hide_upload_warn).isChecked =
            cfg.optBoolean("sync_hide_upload_warning", false)
        findViewById<SwitchMaterial>(R.id.sw_show_up_progress).isChecked =
            cfg.optBoolean("show_upload_progress", true)
        findViewById<SwitchMaterial>(R.id.sw_show_up_done).isChecked =
            cfg.optBoolean("show_upload_done", true)
        findViewById<SwitchMaterial>(R.id.sw_show_dl_progress).isChecked =
            cfg.optBoolean("show_download_progress", true)
        findViewById<SwitchMaterial>(R.id.sw_show_dl_done).isChecked =
            cfg.optBoolean("show_download_done", true)
        setText(R.id.et_ftp_host, cfg.optString("ftp_host", ""))
        setText(R.id.et_ftp_port, cfg.optInt("ftp_port", 21).toString())
        setText(R.id.et_ftp_user, cfg.optString("ftp_user", ""))
        setText(R.id.et_ftp_pass, cfg.optString("ftp_password", ""))
        setText(R.id.et_ftp_path, cfg.optString("ftp_path", "/"))
        setText(R.id.et_s3_endpoint, cfg.optString("s3_endpoint", ""))
        setText(R.id.et_s3_region, cfg.optString("s3_region", ""))
        setText(R.id.et_s3_bucket, cfg.optString("s3_bucket", ""))
        setText(R.id.et_s3_access, cfg.optString("s3_access_key", ""))
        setText(R.id.et_s3_secret, cfg.optString("s3_secret_key", ""))
        setText(R.id.et_s3_path, cfg.optString("s3_path", ""))
        setText(R.id.et_r2_account, cfg.optString("r2_account_id", ""))
        setText(R.id.et_r2_access, cfg.optString("r2_access_key_id", ""))
        setText(R.id.et_r2_secret, cfg.optString("r2_secret_access_key", ""))
        setText(R.id.et_r2_bucket, cfg.optString("r2_bucket", ""))
        setText(R.id.et_r2_path, cfg.optString("r2_path", ""))
        setText(R.id.et_wd_url, cfg.optString("webdav_url", ""))
        setText(R.id.et_wd_user, cfg.optString("webdav_user", ""))
        setText(R.id.et_wd_pass, cfg.optString("webdav_password", ""))
        setText(R.id.et_wd_path, cfg.optString("webdav_path", ""))
        findViewById<SwitchMaterial>(R.id.sw_webdav_insecure).isChecked =
            cfg.optBoolean("webdav_allow_insecure", false)
        setText(R.id.et_lan_port, cfg.optInt("lan_port", 17852).toString())
        setText(R.id.et_lan_secret, cfg.optString("lan_secret", ""))
        findViewById<SwitchMaterial>(R.id.sw_overlay).isChecked =
            cfg.optBoolean("overlay_enabled", false)
        findViewById<SwitchMaterial>(R.id.sw_overlay_qq).isChecked =
            cfg.optBoolean("overlay_app_qq", true)
        findViewById<SwitchMaterial>(R.id.sw_overlay_tim).isChecked =
            cfg.optBoolean("overlay_app_tim", true)
        findViewById<SwitchMaterial>(R.id.sw_overlay_wechat).isChecked =
            cfg.optBoolean("overlay_app_wechat", true)
        findViewById<SwitchMaterial>(R.id.sw_overlay_telegram).isChecked =
            cfg.optBoolean("overlay_app_telegram", true)
    }

    private fun setupOverlay() {
        // 悬浮联想带权限引导，开关即时落盘，避免授予权限后忘点保存导致不生效
        bindOverlaySwitch(R.id.sw_overlay, "overlay_enabled", false)
        bindOverlaySwitch(R.id.sw_overlay_qq, "overlay_app_qq", true)
        bindOverlaySwitch(R.id.sw_overlay_tim, "overlay_app_tim", true)
        bindOverlaySwitch(R.id.sw_overlay_wechat, "overlay_app_wechat", true)
        bindOverlaySwitch(R.id.sw_overlay_telegram, "overlay_app_telegram", true)
        findViewById<View>(R.id.btn_overlay_perm).setOnClickListener { requestOverlayPermission() }
        refreshOverlayStatus()
    }

    private fun bindOverlaySwitch(id: Int, key: String, default: Boolean) {
        findViewById<SwitchMaterial>(id).setOnCheckedChangeListener { _, checked ->
            if (ConfigStore.get(this).optBoolean(key, default) != checked) {
                ConfigStore.set(this, key, checked)
                ConfigStore.save(this)
            }
            if (id == R.id.sw_overlay) {
                if (checked) requestOverlayPermission()
                refreshOverlayStatus()
            }
        }
    }

    private fun refreshOverlayStatus() {
        val tv = findViewById<TextView>(R.id.tv_overlay_status) ?: return
        if (!findViewById<SwitchMaterial>(R.id.sw_overlay).isChecked) {
            tv.text = getString(R.string.overlay_status_off)
            return
        }
        val canOverlay = TypedTextService.isOverlayAllowed(this)
        val a11y = TypedTextService.isEnabled(this)
        tv.text = when {
            canOverlay && a11y -> getString(R.string.overlay_status_ready)
            canOverlay -> getString(R.string.overlay_status_need_a11y)
            a11y -> getString(R.string.overlay_status_need_overlay)
            else -> getString(R.string.overlay_status_need_both)
        }
    }

    /** 依次补齐悬浮窗与无障碍权限：先悬浮窗，回来后再引导开启无障碍 */
    private fun requestOverlayPermission() {
        if (!TypedTextService.isOverlayAllowed(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            try {
                startActivity(intent)
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                } catch (e2: Exception) {
                    toast(getString(R.string.overlay_status_need_overlay))
                }
            }
            return
        }
        if (!TypedTextService.isEnabled(this)) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                toast(getString(R.string.overlay_status_need_a11y))
            }
            return
        }
        toast(getString(R.string.overlay_status_ready))
    }

    private fun setText(id: Int, value: String) {
        findViewById<EditText>(id).setText(value)
    }

    /** 标签/分组写入同步清单的关闭确认：取消恢复为开，确认保持关闭（保存时落盘） */
    private fun setupManifestGuards() {
        bindManifestGuard(R.id.sw_manifest_tags, R.string.manifest_tags_disable_message)
        bindManifestGuard(R.id.sw_manifest_collections, R.string.manifest_collections_disable_message)
    }

    private fun bindManifestGuard(id: Int, messageRes: Int) {
        val sw = findViewById<SwitchMaterial>(id)
        sw.setOnCheckedChangeListener { button, checked ->
            if (!checked && !suppressManifestGuard) {
                android.app.AlertDialog.Builder(this)
                    .setTitle(getString(R.string.manifest_disable_title))
                    .setMessage(getString(messageRes))
                    .setPositiveButton(getString(R.string.ok), null)
                    .setNegativeButton(getString(R.string.cancel)) { _, _ ->
                        restoreManifestSwitch(button)
                    }
                    .setOnCancelListener { restoreManifestSwitch(sw) }
                    .show()
            }
        }
    }

    private fun restoreManifestSwitch(sw: CompoundButton) {
        suppressManifestGuard = true
        sw.isChecked = true
        suppressManifestGuard = false
    }

    private fun setupButtons() {
        findViewById<View>(R.id.btn_save).setOnClickListener { saveConfig() }
        findViewById<View>(R.id.btn_reset).setOnClickListener {
            val oldQuality = Thumbnailer.clampQuality(
                ConfigStore.getInt(this, "thumbnail_quality", Thumbnailer.DEFAULT_QUALITY)
            )
            val oldPending = ConfigStore.getBoolean(this, "thumbnail_quality_pending", false)
            ConfigStore.reset(this)
            ConfigStore.reload(this)
            loadConfig()
            applyGalleryVisibilityAsync()
            val newQuality = Thumbnailer.clampQuality(
                ConfigStore.getInt(this, "thumbnail_quality", Thumbnailer.DEFAULT_QUALITY)
            )
            if (oldQuality != newQuality || oldPending) {
                rebuildThumbnails(newQuality)
            }
            toast(getString(R.string.config_reset))
        }
        findViewById<TextView>(R.id.btn_test_connection).setOnClickListener { testConnection() }
        findViewById<TextView>(R.id.btn_check_sync_status).setOnClickListener {
            runSync(R.id.btn_check_sync_status, R.string.sync_checking) { CloudSync.checkSyncStatus(this) }
        }
        findViewById<TextView>(R.id.btn_sync_push).setOnClickListener { runCloudSync(isUpload = true) }
        findViewById<TextView>(R.id.btn_sync_pull).setOnClickListener { runCloudSync(isUpload = false) }
        findViewById<TextView>(R.id.btn_sync_orphans).setOnClickListener { confirmCleanupOrphans() }
        findViewById<TextView>(R.id.btn_danger_local).setOnClickListener { confirmDeleteLocal() }
        findViewById<TextView>(R.id.btn_danger_cloud).setOnClickListener { confirmDeleteCloud() }
        findViewById<TextView>(R.id.btn_check_update).setOnClickListener { checkUpdate() }
    }

    private val exportLogsLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri != null) writeLogsTo(uri)
        }

    private val backupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) runBackup(uri)
        }

    private val restoreLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                result.data?.data?.let { confirmRestore(it) }
            }
        }

    private val storageDirLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                result.data?.data?.let { onStorageDirPicked(it) }
            }
        }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result?.contents ?: return@registerForActivityResult
        handleLanQr(contents)
    }

    @Volatile
    private var migrationBusy = false

    private fun setupStorage() {
        refreshStorageUi()
        findViewById<TextView>(R.id.btn_change_storage).setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            storageDirLauncher.launch(intent)
        }
        findViewById<TextView>(R.id.btn_migrate_storage).setOnClickListener {
            confirmMigrateStorage()
        }
        updateGallerySwitch()
    }

    private fun refreshStorageUi() {
        findViewById<TextView>(R.id.tv_storage_path).text =
            getString(R.string.storage_current, StoragePaths.describeDataLocation(this))
        val migrate = findViewById<TextView>(R.id.btn_migrate_storage)
        val internal = StoragePaths.isInternalDataDir(this)
        val allowed = StoragePaths.canMigrateInternalExternal(this) && !migrationBusy
        migrate.isEnabled = allowed
        migrate.alpha = if (allowed) 1f else 0.45f
        migrate.text = getString(
            if (internal) R.string.btn_migrate_storage_external
            else R.string.btn_migrate_storage_internal
        )
    }

    private fun confirmMigrateStorage() {
        if (!StoragePaths.canMigrateInternalExternal(this)) {
            toast(getString(R.string.storage_migrate_unsupported))
            return
        }
        if (migrationBusy || StorageMigrator.isMigrating()) {
            toast(getString(R.string.storage_migrate_busy))
            return
        }
        if (CloudSync.transferState().active) {
            toast(getString(R.string.storage_migrate_sync_active))
            return
        }
        val internal = StoragePaths.isInternalDataDir(this)
        val target = if (internal) StoragePaths.defaultExternalDir(this) else StoragePaths.internalDir(this)
        val current = StoragePaths.describeDataLocation(this)
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.storage_migrate_title)
            .setMessage(getString(R.string.storage_migrate_message, current, target.absolutePath))
            .setPositiveButton(R.string.ok) { _, _ -> migrateStorage(target) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun migrateStorage(target: File) {
        if (migrationBusy || StorageMigrator.isMigrating()) {
            toast(getString(R.string.storage_migrate_busy))
            return
        }
        migrationBusy = true
        refreshStorageUi()
        val dialog = SyncProgressDialog.show(this, getString(R.string.storage_migrate_title))
        Thread {
            var last = 0L
            val result = try {
                StorageMigrator.migrate(applicationContext, target) { copied, total, name ->
                    dialog.progress.bytesTotal = total
                    dialog.progress.report((copied - last).coerceAtLeast(0L), name)
                    last = copied
                }
            } catch (e: Exception) {
                StorageMigrator.Result(false, target, e.message)
            }
            if (result.ok) {
                try {
                    StoragePaths.applyGalleryVisibility(applicationContext, forceRescan = true)
                } catch (e: Exception) {
                    // ignore
                }
                ConfigStore.reload(applicationContext)
            }
            runOnUiThread {
                migrationBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                dialog.dismiss()
                refreshStorageUi()
                updateGallerySwitch()
                if (result.ok) {
                    setResult(RESULT_OK)
                    toast(getString(R.string.storage_migrate_done))
                } else {
                    toast(getString(R.string.storage_migrate_failed, result.error ?: "error"))
                }
            }
        }.start()
    }

    private fun setupThumbnailQuality() {
        val seek = findViewById<SeekBar>(R.id.sb_thumb_quality)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val quality = Thumbnailer.clampQuality(progress)
                findViewById<TextView>(R.id.tv_thumb_quality).text =
                    getString(R.string.thumbnail_quality_value, quality)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    /** 相册隐藏只对自定义目录有意义；默认位置在应用私有目录，系统相册不会扫描 */
    private fun updateGallerySwitch() {
        val custom = StoragePaths.useSaf(this)
        findViewById<SwitchMaterial>(R.id.sw_hide_gallery).isEnabled = custom
        findViewById<TextView>(R.id.tv_hide_gallery_hint).text = getString(
            if (custom) R.string.hide_gallery_hint_custom else R.string.hide_gallery_hint_default
        )
    }

    private fun onStorageDirPicked(uri: Uri) {
        if (!StoragePaths.persistDataTree(this, uri)) {
            toast(getString(R.string.storage_pick_not_writable))
            return
        }
        if (StoragePaths.dataTreeUri(this) == uri) return
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.storage_transfer_title))
            .setMessage(getString(R.string.storage_transfer_message))
            .setPositiveButton(getString(R.string.storage_transfer)) { _, _ ->
                moveDataToTree(uri)
            }
            .setNegativeButton(getString(R.string.storage_no_transfer)) { _, _ ->
                applyStorageTree(uri)
            }
            .show()
    }

    private fun moveDataToTree(newTree: Uri) {
        Thread {
            try {
                val oldRoot = StoragePaths.dataRoot(this)
                val newRoot = StorFile.safRoot(this, newTree)
                // 只迁移 cache/thumbnails 两个数据目录，memes.db 始终留在真实路径不迁移
                for (name in listOf("cache", "thumbnails")) {
                    val src = oldRoot.child(name)
                    if (src.exists) {
                        copyChildren(src, newRoot.childOrCreateDir(name))
                        deleteStor(src)
                    }
                }
                runOnUiThread {
                    applyStorageTree(newTree)
                    toast(getString(R.string.storage_moved))
                }
            } catch (e: Exception) {
                runOnUiThread { toast(getString(R.string.storage_move_failed)) }
            }
        }.start()
    }

    private fun copyChildren(srcDir: StorFile, dstDir: StorFile) {
        srcDir.listFiles().forEach { child ->
            if (child.isDirectory) {
                copyChildren(child, dstDir.childOrCreateDir(child.name))
            } else {
                dstDir.createFile(child.name, "application/octet-stream").copyFrom(child)
            }
        }
    }

    private fun deleteStor(stor: StorFile) {
        if (stor.isDirectory) {
            stor.listFiles().forEach { deleteStor(it) }
        }
        stor.delete()
    }

    private fun applyStorageTree(uri: Uri) {
        StoragePaths.setDataTree(this, uri)
        ConfigStore.invalidate()
        applyGalleryVisibilityAsync()
        updateGallerySwitch()
        refreshStorageUi()
    }

    /** 后台同步 .nomedia；失败时提示开关未真正生效 */
    private fun applyGalleryVisibilityAsync(forceRescan: Boolean = false) {
        Thread {
            if (!StoragePaths.applyGalleryVisibility(applicationContext, forceRescan)) {
                runOnUiThread { toast(getString(R.string.hide_gallery_apply_failed)) }
            }
        }.start()
    }

    // ─── 局域网互联 ───

    private var lanConnection: LanClient.LanConnection? = null
    private var discoveredPeers: List<LanClient.LanPeer> = emptyList()

    private fun setupLan() {
        findViewById<TextView>(R.id.tv_lan_status).text = getString(R.string.lan_status_disconnected)
        findViewById<TextView>(R.id.btn_lan_scan).setOnClickListener { scanLan() }
        findViewById<TextView>(R.id.btn_lan_connect).setOnClickListener { connectLan() }
        findViewById<TextView>(R.id.btn_lan_direct).setOnClickListener { connectDirect() }
        findViewById<TextView>(R.id.btn_lan_qr).setOnClickListener { scanLanQr() }
        findViewById<TextView>(R.id.btn_lan_usb).setOnClickListener { connectUsb() }
        findViewById<TextView>(R.id.btn_lan_pull).setOnClickListener {
            lanOp(R.id.btn_lan_pull, getString(R.string.btn_lan_pull)) { c, p -> LanClient.pull(this, c, p) }
        }
        findViewById<TextView>(R.id.btn_lan_push).setOnClickListener {
            lanOp(R.id.btn_lan_push, getString(R.string.btn_lan_push)) { c, p -> LanClient.push(this, c, p) }
        }
        findViewById<TextView>(R.id.btn_lan_pull_config).setOnClickListener {
            configOp(pull = true)
        }
        findViewById<TextView>(R.id.btn_lan_push_config).setOnClickListener {
            configOp(pull = false)
        }
        findViewById<TextView>(R.id.btn_lan_pull_key).setOnClickListener {
            keyOp(R.id.btn_lan_pull_key, pull = true)
        }
        findViewById<TextView>(R.id.btn_lan_push_key).setOnClickListener {
            keyOp(R.id.btn_lan_push_key, pull = false)
        }
        updateKeyRow()
    }

    /** 密钥同步按钮可见性：仅在电脑端允许密钥传输（allow_secret_config=true）时显示 */
    private fun updateKeyRow() {
        val row = findViewById<android.view.View>(R.id.lan_key_row)
        val conn = lanConnection
        row.visibility = if (conn != null && conn.allowSecretConfig) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }
    }

    /** 配置同步：拉取（电脑→手机）或推送（手机→电脑）独立按钮，进度对话框 + Toast 结果 */
    private fun configOp(pull: Boolean) {
        val conn = lanConnection
        if (conn == null) {
            toast(getString(R.string.lan_status_disconnected))
            return
        }
        val btnId = if (pull) R.id.btn_lan_pull_config else R.id.btn_lan_push_config
        val btn = findViewById<TextView>(btnId)
        btn.isEnabled = false
        val label = getString(if (pull) R.string.btn_lan_pull_config else R.string.btn_lan_push_config)
        val ui = SyncProgressDialog.show(this, label)
        Thread {
            try {
                if (pull) {
                    LanClient.pullConfig(this, conn)
                    runOnUiThread { toast(getString(R.string.lan_config_pulled)) }
                } else {
                    LanClient.pushConfig(this, conn)
                    runOnUiThread { toast(getString(R.string.lan_config_pushed)) }
                }
            } catch (e: Exception) {
                runOnUiThread { toast(e.message ?: "同步配置失败") }
            } finally {
                runOnUiThread {
                    ui.dismiss()
                    btn.isEnabled = true
                }
            }
        }.start()
    }

    /** 密钥同步：先弹安全警告，确认后后台执行 */
    private fun keyOp(btnId: Int, pull: Boolean) {
        val conn = lanConnection
        if (conn == null) {
            toast(getString(R.string.lan_status_disconnected))
            return
        }
        if (!conn.allowSecretConfig) {
            toast(getString(R.string.lan_status_disconnected))
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.lan_key_title))
            .setMessage(getString(R.string.lan_key_confirm))
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                runKeyOp(btnId, conn, pull)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    /** 密钥同步后台执行，进度对话框 + Toast 结果 */
    private fun runKeyOp(btnId: Int, conn: LanClient.LanConnection, pull: Boolean) {
        val btn = findViewById<TextView>(btnId)
        btn.isEnabled = false
        val label = getString(if (pull) R.string.btn_lan_pull_key else R.string.btn_lan_push_key)
        val ui = SyncProgressDialog.show(this, label)
        Thread {
            try {
                if (pull) {
                    LanClient.pullConfig(this, conn, includeSecrets = true)
                    runOnUiThread { toast(getString(R.string.lan_key_pulled)) }
                } else {
                    LanClient.pushConfig(this, conn, includeSecrets = true)
                    runOnUiThread { toast(getString(R.string.lan_key_pushed)) }
                }
            } catch (e: Exception) {
                runOnUiThread { toast(e.message ?: "同步密钥失败") }
            } finally {
                runOnUiThread {
                    ui.dismiss()
                    btn.isEnabled = true
                }
            }
        }.start()
    }

    private fun scanLan() {
        val btn = findViewById<TextView>(R.id.btn_lan_scan)
        btn.isEnabled = false
        btn.text = getString(R.string.lan_scanning)
        Thread {
            val port = textOf(R.id.et_lan_port).toIntOrNull() ?: LanClient.DEFAULT_PORT
            val peers = LanClient.discover(this, port)
            runOnUiThread {
                btn.isEnabled = true
                btn.text = getString(R.string.btn_lan_scan)
                discoveredPeers = peers
                val result = findViewById<TextView>(R.id.tv_lan_result)
                if (peers.isEmpty()) {
                    result.visibility = View.VISIBLE
                    result.text = getString(R.string.lan_scan_none)
                } else {
                    result.visibility = View.VISIBLE
                    result.text = getString(R.string.lan_scan_found, peers.size) + "\n" +
                        peers.mapIndexed { i, p ->
                            "${i + 1}. ${p.name}（${p.os} ${p.ver}）" +
                                if (p.needSecret) " 🔒" else ""
                        }.joinToString("\n")
                }
            }
        }.start()
    }

    private fun connectLan() {
        val conn = lanConnection
        if (conn != null) {
            conn.close()
            lanConnection = null
            findViewById<TextView>(R.id.tv_lan_status).text = getString(R.string.lan_status_disconnected)
            findViewById<TextView>(R.id.btn_lan_connect).text = getString(R.string.btn_lan_connect)
            updateKeyRow()
            toast(getString(R.string.lan_status_disconnected))
            return
        }
        val peers = discoveredPeers
        if (peers.isEmpty()) {
            toast(getString(R.string.lan_scan_none))
            return
        }
        val labels = peers.map { "${it.name}（${it.os} ${it.ver}）" }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.lan_pick_peer))
            .setItems(labels) { _, which ->
                doConnect(peers[which])
            }
            .show()
    }

    private fun connectDirect() {
        val raw = textOf(R.id.et_lan_direct).trim()
        val idx = raw.lastIndexOf(':')
        if (idx <= 0 || idx == raw.length - 1) {
            toast(getString(R.string.lan_direct_invalid))
            return
        }
        val ip = raw.substring(0, idx).trim()
        val port = raw.substring(idx + 1).trim().toIntOrNull()
        if (port == null || port !in 1..65535 || ip.isEmpty() || ip.any { it.isWhitespace() }) {
            toast(getString(R.string.lan_direct_invalid))
            return
        }
        doConnect(LanClient.LanPeer(ip = ip, port = port, name = ip, os = "", ver = "", needSecret = false))
    }

    /** USB 直连：电脑端经 ADB 端口转发在本机回环上提供服务，直连 127.0.0.1，无需同一局域网 */
    private fun connectUsb() {
        val port = textOf(R.id.et_lan_port).toIntOrNull() ?: LanClient.DEFAULT_PORT
        if (port !in 1..65535) {
            toast(getString(R.string.lan_direct_invalid))
            return
        }
        if (!adbEnabled()) {
            android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.lan_usb_adb_title))
                .setMessage(getString(R.string.lan_usb_adb_msg))
                .setPositiveButton(getString(R.string.lan_usb_adb_go)) { _, _ ->
                    usbPending = true
                    val intent = Intent("android.settings.APPLICATION_DEVELOPMENT_SETTINGS")
                    try {
                        startActivity(intent)
                    } catch (e: Exception) {
                        usbPending = false
                        toast(e.message ?: getString(R.string.lan_usb_adb_msg))
                    }
                }
                .setNegativeButton(android.R.string.cancel) { d, _ -> d.dismiss() }
                .show()
            return
        }
        toast(getString(R.string.lan_usb_hint))
        findViewById<EditText>(R.id.et_lan_direct).setText("127.0.0.1:$port")
        doConnect(LanClient.LanPeer(ip = "127.0.0.1", port = port, name = "127.0.0.1", os = "", ver = "", needSecret = false))
    }

    /** 读取系统 USB 调试开关（adb_enabled 对应用可见，无需权限）；读失败按已开启处理 */
    private fun adbEnabled(): Boolean {
        return try {
            Settings.Global.getInt(contentResolver, "adb_enabled", 0) == 1
        } catch (e: Exception) {
            true
        }
    }

    /** 扫码直连：调起相机识别二维码（电脑端 LAN 区块生成，内容 = IP + 端口 + 密钥） */
    private fun scanLanQr() {
        val options = ScanOptions()
        options.setDesiredBarcodeFormats(ScanOptions.QR_CODE)
        options.setPrompt(getString(R.string.lan_qr_prompt))
        options.setBeepEnabled(false)
        // 竖屏扫描：与 manifest 的 CaptureActivity screenOrientation=portrait 一致
        options.setOrientationLocked(true)
        qrScanLauncher.launch(options)
    }

    private fun handleLanQr(raw: String) {
        val obj = try {
            org.json.JSONObject(raw.trim())
        } catch (e: Exception) {
            toast(getString(R.string.lan_qr_invalid))
            return
        }
        if (obj.optString("app") != "ohmymeme") {
            toast(getString(R.string.lan_qr_invalid))
            return
        }
        val ip = obj.optString("ip")
        val port = obj.optInt("port", 0)
        if (ip.isEmpty() || port !in 1..65535) {
            toast(getString(R.string.lan_qr_invalid))
            return
        }
        val secret = obj.optString("secret", "")
        findViewById<EditText>(R.id.et_lan_direct).setText("$ip:$port")
        findViewById<EditText>(R.id.et_lan_secret).setText(secret)
        if (secret.isNotEmpty()) toast(getString(R.string.lan_qr_secret_filled))
        doConnect(LanClient.LanPeer(ip = ip, port = port, name = ip, os = "", ver = "", needSecret = secret.isNotEmpty()))
    }

    private fun doConnect(peer: LanClient.LanPeer) {
        val btn = findViewById<TextView>(R.id.btn_lan_connect)
        btn.isEnabled = false
        btn.text = getString(R.string.lan_connecting)
        val secret = textOf(R.id.et_lan_secret)
        Thread {
            try {
                val conn = LanClient.connect(this, peer.ip, peer.port, secret)
                lanConnection?.close()
                lanConnection = conn
                runOnUiThread {
                    btn.isEnabled = true
                    btn.text = getString(R.string.btn_lan_disconnect)
                    val status = if (peer.os.isBlank() && peer.ver.isBlank()) {
                        getString(R.string.lan_status_connected_direct, peer.name)
                    } else {
                        getString(R.string.lan_status_connected, peer.name, peer.os, peer.ver)
                    }
                    findViewById<TextView>(R.id.tv_lan_status).text = status
                    updateKeyRow()
                    toast(status)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    btn.isEnabled = true
                    btn.text = getString(R.string.btn_lan_connect)
                    toast(e.message ?: "连接失败")
                }
            }
        }.start()
    }

    private fun lanOp(btnId: Int, label: String, block: (LanClient.LanConnection, CloudSync.SyncProgress) -> LanClient.LanResult) {
        val conn = lanConnection
        if (conn == null) {
            toast(getString(R.string.lan_status_disconnected))
            return
        }
        val btn = findViewById<TextView>(btnId)
        btn.isEnabled = false
        btn.text = label
        val ui = SyncProgressDialog.show(this, label)
        Thread {
            val result = try {
                block(conn, ui.progress)
            } catch (e: Exception) {
                LanClient.LanResult(errors = 1, failed = listOf(e.message ?: "操作失败"))
            }
            runOnUiThread {
                ui.dismiss()
                btn.isEnabled = true
                btn.text = when (btnId) {
                    R.id.btn_lan_pull -> getString(R.string.btn_lan_pull)
                    R.id.btn_lan_push -> getString(R.string.btn_lan_push)
                    else -> getString(R.string.btn_lan_pull)
                }
                if (result.pulled > 0) {
                    toast(getString(R.string.lan_pull_done, result.pulled, result.skipped, result.errors))
                } else if (result.pushed > 0) {
                    toast(getString(R.string.lan_push_done, result.pushed, result.skipped, result.errors))
                } else if (result.errors > 0) {
                    toast(result.failed.firstOrNull() ?: "操作失败")
                } else {
                    toast(getString(R.string.lan_pull_done, 0, result.skipped, 0))
                }
            }
        }.start()
    }

    private fun setupExportLogs() {
        findViewById<TextView>(R.id.btn_export_logs).setOnClickListener {
            exportLogsLauncher.launch("OhMyMeme-logs.txt")
        }
    }

    private fun setupBackup() {
        findViewById<TextView>(R.id.btn_backup).setOnClickListener {
            val date = java.text.SimpleDateFormat("yyyyMMdd").format(java.util.Date())
            backupLauncher.launch("OhMyMeme-backup-$date.zip")
        }
        findViewById<TextView>(R.id.btn_restore).setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("application/zip", "application/octet-stream")
                )
            }
            restoreLauncher.launch(intent)
        }
    }

    private fun setupDedupe() {
        findViewById<TextView>(R.id.btn_dedupe).setOnClickListener { startDuplicateCheck() }
        findViewById<TextView>(R.id.btn_restore_dedupe).setOnClickListener { pickDedupeBackup() }
    }

    private fun pickDedupeBackup() {
        val backups = BackupManager.dedupeBackups(this)
        if (backups.isEmpty()) {
            toast(getString(R.string.dedupe_restore_none))
            return
        }
        val names = backups.map { it.name }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.dedupe_restore_title)
            .setItems(names) { _, which -> confirmRestoreFile(backups[which]) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startDuplicateCheck() {
        val btn = findViewById<TextView>(R.id.btn_dedupe)
        if (!btn.isEnabled) return
        btn.isEnabled = false
        btn.text = getString(R.string.dedupe_scan_running)
        val app = applicationContext
        CollectionDedupe.execute {
            val report = try {
                CollectionDedupe.scan(app)
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    resetDedupeButton(btn)
                    toast(getString(R.string.dedupe_scan_failed, e.message ?: "error"))
                }
                return@execute
            }
            if (report.groups.isEmpty()) {
                CollectionDedupe.clearPrompted(app)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    resetDedupeButton(btn)
                    toast(getString(R.string.dedupe_none))
                }
                return@execute
            }
            val backup = try {
                CollectionDedupe.backup(app)
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    resetDedupeButton(btn)
                    toast(getString(R.string.dedupe_backup_failed, e.message ?: "error"))
                }
                return@execute
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                resetDedupeButton(btn)
                android.app.AlertDialog.Builder(this)
                    .setTitle(R.string.dedupe_prompt_title)
                    .setMessage(CollectionDedupe.promptMessage(this, report, backup))
                    .setPositiveButton(R.string.dedupe_repair_now) { _, _ -> repairDuplicates(btn) }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun resetDedupeButton(btn: TextView) {
        btn.isEnabled = true
        btn.text = getString(R.string.btn_dedupe)
    }

    private fun repairDuplicates(btn: TextView) {
        btn.isEnabled = false
        btn.text = getString(R.string.dedupe_repair_running)
        dedupeBusy = true
        val app = applicationContext
        CollectionDedupe.execute {
            try {
                val merged = CollectionDedupe.repair(app)
                runOnUiThread {
                    dedupeBusy = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    resetDedupeButton(btn)
                    toast(
                        if (merged > 0) getString(R.string.dedupe_repaired, merged)
                        else getString(R.string.dedupe_none)
                    )
                    if (merged > 0) setResult(RESULT_OK)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    dedupeBusy = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    resetDedupeButton(btn)
                    toast(getString(R.string.dedupe_repair_failed, e.message ?: "error"))
                }
            }
        }
    }

    private fun runBackup(uri: Uri) {
        val btn = findViewById<TextView>(R.id.btn_backup)
        saveConfig()
        btn.isEnabled = false
        btn.text = getString(R.string.backup_running)
        Thread {
            try {
                val out = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("openOutputStream failed")
                val stats = BackupManager.backup(this, out)
                runOnUiThread {
                    btn.isEnabled = true
                    btn.text = getString(R.string.btn_backup)
                    toast(getString(R.string.backup_done, stats.files))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    btn.isEnabled = true
                    btn.text = getString(R.string.btn_backup)
                    toast(getString(R.string.backup_failed, e.message ?: "error"))
                }
            }
        }.start()
    }

    private fun confirmRestore(uri: Uri) {
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.restore_confirm_title))
            .setMessage(getString(R.string.restore_confirm))
            .setPositiveButton(getString(R.string.ok)) { _, _ -> runRestore(uri) }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun confirmRestoreFile(file: File) {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.restore_confirm_title)
            .setMessage(getString(R.string.restore_confirm) + "\n\n" + file.name)
            .setPositiveButton(getString(R.string.ok)) { _, _ -> runRestoreFile(file) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runRestore(uri: Uri) {
        runRestoreTask {
            val tmp = File(cacheDir, "restore_input_${System.nanoTime()}.zip")
            try {
                contentResolver.openInputStream(uri)?.use { inp ->
                    tmp.outputStream().use { out -> inp.copyTo(out) }
                } ?: throw IllegalStateException("openInputStream failed")
                BackupManager.restore(this, tmp)
            } finally {
                tmp.delete()
            }
        }
    }

    private fun runRestoreFile(file: File) {
        toast(getString(R.string.restore_running))
        runRestoreTask { BackupManager.restore(this, file) }
    }

    private fun runRestoreTask(restore: () -> Unit) {
        val btn = findViewById<TextView>(R.id.btn_restore)
        btn.isEnabled = false
        btn.text = getString(R.string.restore_running)
        restoreBusy = true
        Thread {
            try {
                restore()
                // 恢复会替换 config.json，先重载再按新配置维护 .nomedia；被索引过的图片需强制重扫
                ConfigStore.reload(this)
                Thumbnailer.migrateLegacy(this)
                Thumbnailer.clearCaches()
                ThumbLoader.clear()
                val galleryOk = StoragePaths.applyGalleryVisibility(this, forceRescan = true)
                runOnUiThread {
                    restoreBusy = false
                    btn.isEnabled = true
                    btn.text = getString(R.string.btn_restore)
                    loadConfig()
                    setupStorage()
                    setResult(RESULT_OK)
                    toast(getString(R.string.restore_done))
                    if (!galleryOk) toast(getString(R.string.hide_gallery_apply_failed))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    restoreBusy = false
                    btn.isEnabled = true
                    btn.text = getString(R.string.btn_restore)
                    toast(getString(R.string.restore_failed, e.message ?: "error"))
                }
            }
        }.start()
    }

    /** 控制中心快捷开关：弹出操作指引（系统磁贴需用户手动从快捷设置编辑面板添加） */
    private fun setupQuickSettings() {
        findViewById<TextView>(R.id.btn_add_qs_tile).setOnClickListener {
            android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.qs_tile_title))
                .setMessage(getString(R.string.qs_tile_add_instructions))
                .setPositiveButton(getString(R.string.ok), null)
                .show()
        }
    }

    private fun writeLogsTo(uri: Uri) {
        Thread {
            try {
                val sb = StringBuilder()
                val pid = android.os.Process.myPid()
                val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "--pid=$pid", "*:D"))
                BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                    lines.forEach { sb.append(it).append('\n') }
                }
                val err = BufferedReader(InputStreamReader(proc.errorStream)).useLines { lines ->
                    lines.joinToString("\n")
                }
                proc.waitFor()
                val header = StringBuilder()
                header.append("OhMyMeme log export ").append(currentVersionName())
                    .append(" pid=").append(pid).append('\n')
                header.append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(java.util.Date())).append('\n')
                header.append("--- logcat ---\n")
                header.append(sb)
                if (err.isNotBlank()) {
                    header.append("--- logcat error ---\n").append(err).append('\n')
                }
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(header.toString().toByteArray(Charsets.UTF_8))
                } ?: run {
                    runOnUiThread { toast(getString(R.string.log_export_failed)) }
                    return@Thread
                }
                runOnUiThread { toast(getString(R.string.log_export_done)) }
            } catch (e: Exception) {
                runOnUiThread { toast(getString(R.string.log_export_failed)) }
            }
        }.start()
    }

    /** 测试连接：WebDAV 证书不受信任时确认是否忽略校验并重试 */
    private fun testConnection() {
        saveConfig()
        val btn = findViewById<TextView>(R.id.btn_test_connection)
        val original = btn.text.toString()
        btn.isEnabled = false
        btn.text = getString(R.string.sync_testing)
        Thread {
            val result = try {
                CloudSync.syncTest(this)
            } catch (e: Exception) {
                e.message ?: "sync failed"
            }
            runOnUiThread {
                btn.isEnabled = true
                btn.text = original
                if (result.startsWith(CloudSync.ERR_SSL_UNTRUSTED)) {
                    promptInsecureCertificate(result.removePrefix(CloudSync.ERR_SSL_UNTRUSTED))
                } else {
                    toast(result)
                }
            }
        }.start()
    }

    private fun promptInsecureCertificate(detail: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.webdav_ssl_untrusted_title))
            .setMessage(getString(R.string.webdav_ssl_untrusted_message, detail))
            .setPositiveButton(getString(R.string.webdav_ssl_continue)) { _, _ ->
                findViewById<SwitchMaterial>(R.id.sw_webdav_insecure).isChecked = true
                ConfigStore.set(this, "webdav_allow_insecure", true)
                ConfigStore.save(this)
                testConnection()
            }
            .setNegativeButton(getString(R.string.webdav_ssl_abort), null)
            .show()
    }

    private fun runSync(btnId: Int, progressRes: Int, block: () -> Any) {
        saveConfig()
        val btn = findViewById<TextView>(btnId)
        val original = btn.text.toString()
        btn.isEnabled = false
        btn.text = getString(progressRes)
        Thread {
            val result = try {
                block()
            } catch (e: Exception) {
                e.message ?: "sync failed"
            }
            runOnUiThread {
                btn.isEnabled = true
                btn.text = original
                when (result) {
                    is String -> toast(result)
                    is CloudSync.SyncResult -> toast(syncSummary(result))
                    else -> toast(result.toString())
                }
            }
        }.start()
    }

    /** 设置页云端上传/下载（进度条/完成弹窗对齐主界面 quickSync 与桌面端） */
    private fun runCloudSync(isUpload: Boolean) {
        saveConfig()
        val cfg = ConfigStore.get(this)
        val showProgress = cfg.optBoolean(
            if (isUpload) "show_upload_progress" else "show_download_progress", true
        )
        val showDone = cfg.optBoolean(
            if (isUpload) "show_upload_done" else "show_download_done", true
        )
        val title = getString(if (isUpload) R.string.sync_pushing else R.string.sync_pulling)
        val doneTitle = getString(
            if (isUpload) R.string.sync_upload_done_title else R.string.sync_download_done_title
        )
        val btn = findViewById<TextView>(if (isUpload) R.id.btn_sync_push else R.id.btn_sync_pull)
        val ui = if (showProgress) SyncProgressDialog.show(this, title) else null
        val progress = ui?.progress ?: CloudSync.SyncProgress()
        btn.isEnabled = false
        Thread {
            val result = try {
                if (isUpload) CloudSync.push(this, progress) else CloudSync.pull(this, progress)
            } catch (e: Exception) {
                e.message ?: "sync failed"
            }
            runOnUiThread {
                btn.isEnabled = true
                val background = ui?.inBackground ?: false
                ui?.dismiss()
                when (result) {
                    is CloudSync.SyncResult -> {
                        if (!background && showDone) {
                            SyncProgressDialog.showDone(this, doneTitle, syncSummary(result))
                        } else {
                            toast(syncSummary(result))
                        }
                    }
                    is String -> toast(result)
                    else -> toast(result.toString())
                }
            }
        }.start()
    }

    private fun syncSummary(r: CloudSync.SyncResult): String {
        val parts = mutableListOf<String>()
        if (r.uploaded > 0) parts.add("上传 ${r.uploaded}")
        if (r.downloaded > 0) parts.add("下载 ${r.downloaded}")
        if (r.skipped > 0) parts.add("跳过 ${r.skipped}")
        if (r.deleted > 0) parts.add("删除 ${r.deleted}")
        if (r.removedLocal > 0) parts.add("移除本地 ${r.removedLocal}")
        if (r.errors > 0) parts.add("失败 ${r.errors}")
        val base = if (parts.isEmpty()) "同步完成" else "同步完成：" + parts.joinToString("，")
        if (r.failed.isNotEmpty()) {
            return base + "\n" + r.failed.take(5).joinToString("，")
        }
        return base
    }

    private fun confirmDeleteLocal() {
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.danger_title))
            .setMessage(getString(R.string.danger_delete_local))
            .setPositiveButton(getString(R.string.ctx_delete)) { _, _ ->
                runSync(R.id.btn_danger_local, R.string.sync_testing) {
                    val n = CloudSync.deleteAllLocal(this)
                    "已删除本地 $n 个表情包"
                }
            }
            .setNegativeButton(getString(R.string.update_later), null)
            .show()
    }

    private fun confirmDeleteCloud() {
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.danger_title))
            .setMessage(getString(R.string.danger_delete_cloud))
            .setPositiveButton(getString(R.string.ctx_delete)) { _, _ ->
                runSync(R.id.btn_danger_cloud, R.string.sync_testing) {
                    val (ok, msg) = CloudSync.deleteAllRemote(this)
                    if (ok) msg else "删除失败：$msg"
                }
            }
            .setNegativeButton(getString(R.string.update_later), null)
            .show()
    }

    private fun confirmCleanupOrphans() {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.btn_sync_orphans)
            .setMessage(R.string.orphan_cleanup_confirm)
            .setPositiveButton(R.string.ok) { _, _ ->
                runSync(R.id.btn_sync_orphans, R.string.sync_testing) {
                    val (ok, msg) = CloudSync.cleanupRemoteOrphans(this, delete = true)
                    if (ok) msg else "清理失败：$msg"
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun checkUpdate() {
        val btn = findViewById<TextView>(R.id.btn_check_update)
        btn.isEnabled = false
        btn.text = getString(R.string.checking_update)
        Thread {
            val info = UpdateChecker.checkLatest(currentVersionName())
            runOnUiThread {
                btn.isEnabled = true
                btn.text = getString(R.string.btn_check_update)
                if (info.error.isNotEmpty()) {
                    toast(info.error)
                } else if (info.hasUpdate) {
                    showUpdateDialog(info)
                } else {
                    toast(getString(R.string.already_latest))
                }
            }
        }.start()
    }

    private fun showUpdateDialog(info: UpdateChecker.UpdateInfo) {
        android.app.AlertDialog.Builder(this)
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

    private fun saveConfig() {
        val oldType = ConfigStore.get(this).optString("sync_type", "")
        val newType = syncTypes[findViewById<Spinner>(R.id.sp_sync_type).selectedItemPosition]
        if (oldType.isEmpty() && newType.isNotEmpty()) {
            // 首次配置云端：询问是否开启「云端直接使用」（对齐桌面端 showConfirm 开启/关闭）
            android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.cloud_confirm_title))
                .setMessage(getString(R.string.cloud_confirm_message))
                .setPositiveButton(getString(R.string.cloud_enable)) { _, _ ->
                    findViewById<SwitchMaterial>(R.id.sw_cloud_direct).isChecked = true
                    doSaveConfig()
                }
                .setNegativeButton(getString(R.string.cloud_disable)) { _, _ ->
                    findViewById<SwitchMaterial>(R.id.sw_cloud_direct).isChecked = false
                    doSaveConfig()
                }
                .setOnCancelListener { doSaveConfig() }
                .show()
            return
        }
        doSaveConfig()
    }

    /** 关闭相册隐藏会连带移除目录树根的标记，先向用户确认解除整棵目录的隐藏 */
    private fun doSaveConfig() {
        val oldHide = ConfigStore.getBoolean(this, "hide_from_gallery", true)
        val newHide = findViewById<SwitchMaterial>(R.id.sw_hide_gallery).isChecked
        if (oldHide && !newHide) {
            android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.hide_gallery_disable_title))
                .setMessage(getString(R.string.hide_gallery_disable_message))
                .setPositiveButton(getString(R.string.ok)) { _, _ -> writeConfig() }
                .setNegativeButton(getString(R.string.cancel)) { _, _ ->
                    findViewById<SwitchMaterial>(R.id.sw_hide_gallery).isChecked = true
                }
                .setOnCancelListener {
                    findViewById<SwitchMaterial>(R.id.sw_hide_gallery).isChecked = true
                }
                .show()
            return
        }
        writeConfig()
    }

    private fun writeConfig() {
        val oldType = ConfigStore.get(this).optString("sync_type", "")
        val oldCloudDirect = ConfigStore.get(this).optBoolean("cloud_direct", true)
        val oldHideGallery = ConfigStore.getBoolean(this, "hide_from_gallery", true)
        val oldQuality = Thumbnailer.clampQuality(
            ConfigStore.getInt(this, "thumbnail_quality", Thumbnailer.DEFAULT_QUALITY)
        )
        val oldPending = ConfigStore.getBoolean(this, "thumbnail_quality_pending", false)
        val newQuality = Thumbnailer.clampQuality(findViewById<SeekBar>(R.id.sb_thumb_quality).progress)
        val needsRebuild = oldQuality != newQuality || oldPending
        val newType = syncTypes[findViewById<Spinner>(R.id.sp_sync_type).selectedItemPosition]
        val newCloudDirect = findViewById<SwitchMaterial>(R.id.sw_cloud_direct).isChecked
        val newHideGallery = findViewById<SwitchMaterial>(R.id.sw_hide_gallery).isChecked
        ConfigStore.set(this, "clipboard_paste_mode",
            clipboardModes[findViewById<Spinner>(R.id.sp_clipboard_mode).selectedItemPosition])
        ConfigStore.set(this, "auto_play_gif", findViewById<SwitchMaterial>(R.id.sw_gif).isChecked)
        ConfigStore.set(this, "show_uncategorized", findViewById<SwitchMaterial>(R.id.sw_uncategorized).isChecked)
        ConfigStore.set(this, "record_recent_use", findViewById<SwitchMaterial>(R.id.sw_record_recent).isChecked)
        ConfigStore.set(this, "hide_from_gallery", newHideGallery)
        ConfigStore.set(this, "thumbnail_quality", newQuality)
        ConfigStore.set(this, "thumbnail_quality_pending", needsRebuild)
        ConfigStore.set(this, "copy_resize_mode", findViewById<Spinner>(R.id.sp_copy_mode).selectedItemPosition)
        ConfigStore.set(this, "copy_avoid_webp", findViewById<SwitchMaterial>(R.id.sw_copy_avoid_webp).isChecked)
        ConfigStore.set(this, "sync_auto_fetch_index", findViewById<SwitchMaterial>(R.id.sw_sync_fetch).isChecked)
        ConfigStore.set(this, "sync_auto_sync", findViewById<SwitchMaterial>(R.id.sw_sync_auto).isChecked)
        ConfigStore.set(this, "manifest_include_tags", findViewById<SwitchMaterial>(R.id.sw_manifest_tags).isChecked)
        ConfigStore.set(this, "manifest_include_favorites", findViewById<SwitchMaterial>(R.id.sw_manifest_favorites).isChecked)
        ConfigStore.set(this, "manifest_include_collections", findViewById<SwitchMaterial>(R.id.sw_manifest_collections).isChecked)
        ConfigStore.set(this, "cloud_direct", findViewById<SwitchMaterial>(R.id.sw_cloud_direct).isChecked)
        ConfigStore.set(this, "cloud_thumb_auto_push", findViewById<SwitchMaterial>(R.id.sw_cloud_thumb_push).isChecked)
        ConfigStore.set(this, "cloud_thumb_mobile_data", findViewById<SwitchMaterial>(R.id.sw_cloud_thumb_mobile_data).isChecked)
        ConfigStore.set(this, "sync_type", newType)
        ConfigStore.set(this, "sync_delete_remote", findViewById<SwitchMaterial>(R.id.sw_delete_remote).isChecked)
        ConfigStore.set(this, "sync_remove_local", findViewById<SwitchMaterial>(R.id.sw_remove_local).isChecked)
        ConfigStore.set(this, "sync_hide_upload_warning", findViewById<SwitchMaterial>(R.id.sw_hide_upload_warn).isChecked)
        ConfigStore.set(this, "show_upload_progress", findViewById<SwitchMaterial>(R.id.sw_show_up_progress).isChecked)
        ConfigStore.set(this, "show_upload_done", findViewById<SwitchMaterial>(R.id.sw_show_up_done).isChecked)
        ConfigStore.set(this, "show_download_progress", findViewById<SwitchMaterial>(R.id.sw_show_dl_progress).isChecked)
        ConfigStore.set(this, "show_download_done", findViewById<SwitchMaterial>(R.id.sw_show_dl_done).isChecked)

        ConfigStore.set(this, "ftp_host", textOf(R.id.et_ftp_host))
        ConfigStore.set(this, "ftp_port", textOf(R.id.et_ftp_port).toIntOrNull() ?: 21)
        ConfigStore.set(this, "ftp_user", textOf(R.id.et_ftp_user))
        ConfigStore.set(this, "ftp_password", textOf(R.id.et_ftp_pass))
        ConfigStore.set(this, "ftp_path", textOf(R.id.et_ftp_path))
        ConfigStore.set(this, "s3_endpoint", textOf(R.id.et_s3_endpoint))
        ConfigStore.set(this, "s3_region", textOf(R.id.et_s3_region))
        ConfigStore.set(this, "s3_bucket", textOf(R.id.et_s3_bucket))
        ConfigStore.set(this, "s3_access_key", textOf(R.id.et_s3_access))
        ConfigStore.set(this, "s3_secret_key", textOf(R.id.et_s3_secret))
        ConfigStore.set(this, "s3_path", textOf(R.id.et_s3_path))
        ConfigStore.set(this, "s3_addressing_style",
            if (findViewById<Spinner>(R.id.sp_s3_addressing).selectedItemPosition == 1) "path" else "virtual")
        ConfigStore.set(this, "s3_signature_version",
            if (findViewById<Spinner>(R.id.sp_s3_signature).selectedItemPosition == 1) "s3v4" else "s3")
        ConfigStore.set(this, "r2_account_id", textOf(R.id.et_r2_account))
        ConfigStore.set(this, "r2_access_key_id", textOf(R.id.et_r2_access))
        ConfigStore.set(this, "r2_secret_access_key", textOf(R.id.et_r2_secret))
        ConfigStore.set(this, "r2_bucket", textOf(R.id.et_r2_bucket))
        ConfigStore.set(this, "r2_path", textOf(R.id.et_r2_path))
        ConfigStore.set(this, "webdav_url", textOf(R.id.et_wd_url))
        ConfigStore.set(this, "webdav_user", textOf(R.id.et_wd_user))
        ConfigStore.set(this, "webdav_password", textOf(R.id.et_wd_pass))
        ConfigStore.set(this, "webdav_path", textOf(R.id.et_wd_path))
        ConfigStore.set(this, "webdav_allow_insecure",
            findViewById<SwitchMaterial>(R.id.sw_webdav_insecure).isChecked)
        ConfigStore.set(this, "lan_port", textOf(R.id.et_lan_port).toIntOrNull() ?: 17852)
        ConfigStore.set(this, "lan_secret", textOf(R.id.et_lan_secret))
        ConfigStore.set(this, "overlay_enabled", findViewById<SwitchMaterial>(R.id.sw_overlay).isChecked)
        ConfigStore.set(this, "overlay_app_qq", findViewById<SwitchMaterial>(R.id.sw_overlay_qq).isChecked)
        ConfigStore.set(this, "overlay_app_tim", findViewById<SwitchMaterial>(R.id.sw_overlay_tim).isChecked)
        ConfigStore.set(this, "overlay_app_wechat", findViewById<SwitchMaterial>(R.id.sw_overlay_wechat).isChecked)
        ConfigStore.set(this, "overlay_app_telegram", findViewById<SwitchMaterial>(R.id.sw_overlay_telegram).isChecked)

        ConfigStore.save(this)
        ConfigStore.reload(this)
        if (oldType != newType || oldCloudDirect != newCloudDirect) {
            CloudSync.clearCloudCache(this)
        }
        if (oldHideGallery != newHideGallery) {
            applyGalleryVisibilityAsync()
        }
        if (needsRebuild) {
            rebuildThumbnails(newQuality)
        }
        android.util.Log.d(TAG, "saveConfig done")
        refreshOverlayStatus()
        toast(getString(R.string.config_saved))
    }

    private fun rebuildThumbnails(quality: Int) {
        toast(getString(R.string.thumbnail_quality_rebuilt, quality))
        Thread {
            var resetOk = false
            try {
                ConfigStore.set(applicationContext, "thumbnail_quality_pending", true)
                ConfigStore.save(applicationContext)
                val reset = Thumbnailer.resetAll(applicationContext)
                if (reset.failed > 0) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            toast(getString(R.string.thumbnail_quality_reset_failed))
                        }
                    }
                    return@Thread
                }
                resetOk = true
                ConfigStore.set(applicationContext, "thumbnail_quality_pending", false)
                ConfigStore.save(applicationContext)
                ThumbLoader.clear()
                ThumbLoader.warmUp(applicationContext)
                val cfg = ConfigStore.get(applicationContext)
                if (cfg.optBoolean("cloud_direct", true) && cfg.optString("sync_type", "").isNotEmpty()) {
                    CloudSync.prefetchCloudThumbs(applicationContext)
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "rebuild thumbs failed: $e")
            } finally {
                if (!resetOk) {
                    ConfigStore.set(applicationContext, "thumbnail_quality_pending", true)
                    ConfigStore.save(applicationContext)
                }
            }
        }.start()
    }

    private fun textOf(id: Int): String {
        return findViewById<EditText>(id).text?.toString() ?: ""
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
