package com.lateapex.collie.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.ServerId
import kotlinx.coroutines.launch

/** Native delivery enrollment is managed independently for each committed server owner. */
class NativeNotificationsActivity : AppCompatActivity() {
    private val app get() = (application as CollieApplication).container
    private val runtime get() = app.nativePush
    private lateinit var content: LinearLayout
    private var pendingServerId: ServerId? = null
    private var pendingServerIncarnation: String? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val saved = pendingServerId
        val incarnation = pendingServerIncarnation
        clearPendingPermission()
        if (granted) {
            if (saved != null && incarnation != null && app.serverRegistry.find(saved)?.let {
                    it.credentialIncarnationId == incarnation && it.activeConnection?.isPaired == true
                } == true) enable(saved, incarnation)
        }
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingServerId = savedInstanceState?.getString("pendingServerId")?.let(ServerId::parse)
        pendingServerIncarnation = savedInstanceState?.getString("pendingServerIncarnation")
        window.prepareEdgeToEdgeContent()
        title = getString(R.string.native_notifications_title)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(24)) }
        content.addView(TextView(this).apply { text = getString(R.string.native_notifications_setup) })
        content.addView(MaterialButton(this).apply {
            text = getString(R.string.native_notifications_channel_settings)
            setOnClickListener {
                val channel = com.lateapex.collie.notifications.NativePushRuntime.CHANNEL
                val manager = getSystemService(NotificationManager::class.java)
                val settings = if (manager.areNotificationsEnabled() && manager.getNotificationChannel(channel) != null) {
                    Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, channel)
                } else {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                }
                startActivity(settings.putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
        })
        val root = ScrollView(this).apply { isFillViewport = true; addView(content) }
        setContentView(root)
        window.applySafeContentInsets(root)
        root.applyAppTypeface()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                runtime.statusChanges.collect { refresh() }
            }
        }
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingServerId", pendingServerId?.value)
        outState.putString("pendingServerIncarnation", pendingServerIncarnation)
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        if (!::content.isInitialized) return
        content.removeViews(2, (content.childCount - 2).coerceAtLeast(0))
        val capture = app.serverRegistry.capture()
        capture.records.forEach { record ->
            // Friendly names can repeat. Include the validated endpoint in visible and spoken actions.
            val serverLabel = "${record.savedServer.friendlyName} · ${record.normalizedBaseUrl.value}"
            val label = TextView(this).apply {
                text = "$serverLabel\n${runtime.status(record.serverId)}"
                textSize = 17f
                setPadding(0, dp(16), 0, dp(4))
            }
            content.addView(label)
            val actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            actions.addView(MaterialButton(this).apply {
                text = getString(R.string.native_notifications_enable)
                contentDescription = "$text · $serverLabel"
                isEnabled = record.credentialIncarnationId != null && record.activeConnection?.isPaired == true
                setOnClickListener { requestEnable(record.serverId, record.credentialIncarnationId) }
            })
            actions.addView(MaterialButton(this).apply {
                text = getString(R.string.native_notifications_disable)
                contentDescription = "$text · $serverLabel"
                isEnabled = record.credentialIncarnationId != null
                setOnClickListener {
                    record.credentialIncarnationId?.let { incarnation ->
                        lifecycleScope.launch { runtime.disable(record.serverId, incarnation); refresh() }
                    }
                }
            })
            content.addView(actions)
        }

    }

    private fun requestEnable(serverId: ServerId, incarnation: String?) {
        if (incarnation == null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) enable(serverId, incarnation)
        else {
            clearPendingPermission()
            pendingServerId = serverId
            pendingServerIncarnation = incarnation
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun clearPendingPermission() {
        pendingServerId = null
        pendingServerIncarnation = null
    }

    private fun enable(serverId: ServerId, incarnation: String) {
        lifecycleScope.launch {
            if (!runtime.enable(this@NativeNotificationsActivity, serverId, incarnation)) {
                Toast.makeText(this@NativeNotificationsActivity, R.string.native_notifications_unavailable, Toast.LENGTH_LONG).show()
            }
            refresh()
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
