package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.AgentCapabilitiesResponse
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.AgentCapabilityRow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.launch

/** Read-only capability evidence for the current owning bridge; unmeasured is shown explicitly. */
class AgentCatalogActivity : AppCompatActivity() {
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private val repository get() = destination.repository
    private lateinit var content: LinearLayout
    private lateinit var refresh: MaterialButton
    private var authorityRegistration: AutoCloseable? = null
    @Volatile private var retired = false
    private var custodyActor: com.lateapex.collie.data.ScopedReadContext? = null
    private var inFlight = false
    private var presentationGeneration = 0L
    private lateinit var scope: Scope

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!destination.available) { destination.showUnavailable(this); return }
        val addressed = destination.target
        if (addressed != null && addressed.kind != NavigationTargetKind.CATALOG) {
            destination.showUnavailable(this); return
        }
        window.prepareEdgeToEdgeContent()
        val extraScope = Scope(
            host = intent.getStringExtra(EXTRA_HOST)?.trim()?.takeIf(String::isNotEmpty),
            session = intent.getStringExtra(EXTRA_SESSION)?.trim()?.takeIf(String::isNotEmpty),
        )
        if (addressed != null && ((extraScope.host != null && extraScope.host != addressed.scope.host) ||
                (extraScope.session != null && extraScope.session != addressed.scope.session))) {
            destination.showUnavailable(this); return
        }
        scope = addressed?.scope ?: extraScope
        custodyActor = repository.readContext(scope)
        if (custodyActor == null) { destination.showUnavailable(this); return }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        val scroller = ScrollView(this).apply { addView(content) }
        setContentView(scroller)
        window.applySafeContentInsets(scroller)
        content.addView(text(listOfNotNull(destination.ownerDisplayName, getString(R.string.agent_catalog_title)).joinToString(" · "), 22f, bold = true))
        content.addView(text(getString(R.string.agent_catalog_explanation), 15f))
        refresh = MaterialButton(this).apply {
            text = getString(R.string.agent_catalog_refresh)
            setOnClickListener { load() }
        }
        content.addView(refresh)
        authorityRegistration = repository.onReadContextRetired { event ->
            withRetirementOnMain(event, { custodyActor }) {
                retired = true
                presentationGeneration++
                inFlight = false
                showMessage(getString(R.string.agent_catalog_unavailable))
                refresh.isEnabled = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::content.isInitialized) return
        val actor = custodyActor
        if (retired || actor == null || !repository.isCurrent(actor)) {
            retired = true
            showMessage(getString(R.string.agent_catalog_unavailable))
            refresh.isEnabled = false
        } else load()
    }

    override fun onStop() {
        if (::content.isInitialized) {
            presentationGeneration++
            inFlight = false
            showMessage(getString(R.string.agent_catalog_unavailable))
            if (::refresh.isInitialized) refresh.isEnabled = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        authorityRegistration?.close()
        authorityRegistration = null
        super.onDestroy()
    }

    private fun load() {
        val captured = custodyActor ?: return
        if (inFlight || retired || !repository.isCurrent(captured) || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        inFlight = true
        refresh.isEnabled = false
        val generation = ++presentationGeneration
        showMessage(getString(R.string.agent_catalog_loading))
        lifecycleScope.launch {
            val result = repository.agentCapabilities(scope, captured)
            if (!presentationCurrent(captured, generation)) return@launch
            when (result) {
                is ApiResult.Success -> render(result.value)
                is ApiResult.NotModified -> showMessage(getString(R.string.agent_catalog_unavailable))
                is ApiResult.Failure -> {
                    val failure = result.error as? ApiFailure.Http
                    val unsupported = (result.error as? ApiFailure.Protocol)?.message == "Unsupported agent capability schema" ||
                        failure?.code == "capability.unsupported" || failure?.status == 501 ||
                        (failure?.status == 404 && failure.code == null)
                    showMessage(getString(if (unsupported) R.string.agent_catalog_unsupported else R.string.agent_catalog_unavailable))
                }
            }
            finishLoad(generation)
        }
    }

    private fun render(response: AgentCapabilitiesResponse) {
        clearRenderedRows()
        content.addView(text(getString(R.string.agent_catalog_backend, response.mux), 14f, bold = true))
        content.addView(text(response.note, 14f))
        response.muxCapabilities?.let { capabilities ->
            content.addView(text(getString(
                R.string.agent_catalog_mux_features,
                stateLabel(if (capabilities.agentDetection) "implemented" else "unsupported"),
                stateLabel(if (capabilities.agentSessionRef) "implemented" else "unsupported"),
            ), 14f))
        }
        content.addView(text(getString(R.string.agent_catalog_columns), 13f, bold = true))
        response.rows.forEach { row -> renderRow(row) }
    }

    private fun renderRow(row: AgentCapabilityRow) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
            setBackgroundResource(R.drawable.bg_pane_card)
        }
        card.addView(text(row.label, 17f, bold = true))
        val executable = when (row.executableFound) {
            true -> getString(R.string.agent_catalog_executable_found)
            false -> getString(R.string.agent_catalog_executable_missing)
            null -> getString(R.string.agent_catalog_not_probed)
        }
        val version = row.version ?: getString(R.string.agent_catalog_not_probed)
        card.addView(text(getString(R.string.agent_catalog_launch_line, stateLabel(row.launch), executable, version), 13f))
        card.addView(text(getString(
            R.string.agent_catalog_dimensions,
            stateLabel(row.detection), stateLabel(row.sessionReference), stateLabel(row.journal),
            stateLabel(row.webSemanticDialog), stateLabel(row.webComposer), stateLabel(row.media),
        ), 13f))
        if (row.observedPanes != null || row.observedSessionReferences != null) {
            card.addView(text(getString(
                R.string.agent_catalog_observed,
                row.observedPanes ?: 0,
                row.observedSessionReferences ?: 0,
            ), 12f))
        }
        val evidenceLines = listOf("journal", "semantic", "media").mapNotNull { key ->
            (row.evidence?.get(key) as? JsonPrimitive)?.content?.takeIf(String::isNotBlank)
                ?.let { "$key: $it" }
        }
        if (evidenceLines.isNotEmpty()) card.addView(text(evidenceLines.joinToString("\n"), 12f))
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun stateLabel(value: String): String = getString(when (value) {
        "implemented" -> R.string.agent_catalog_implemented
        "unsupported" -> R.string.agent_catalog_unsupported_cell
        "interface-ready" -> R.string.agent_catalog_interface_ready
        else -> R.string.agent_catalog_unverified
    })

    private fun showMessage(message: String) {
        if (!::content.isInitialized) return
        clearRenderedRows()
        content.addView(text(message, 15f))
    }

    private fun clearRenderedRows() {
        if (!::content.isInitialized) return
        for (index in content.childCount - 1 downTo 3) {
            val child = content.getChildAt(index)
            wipePluginViews(child)
            content.removeViewAt(index)
        }
    }

    private fun presentationCurrent(actor: com.lateapex.collie.data.ScopedReadContext, generation: Long): Boolean =
        generation == presentationGeneration && !retired && custodyActor === actor &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) && repository.isCurrent(actor)

    private fun finishLoad(generation: Long) {
        if (generation != presentationGeneration) return
        inFlight = false
        if (::refresh.isInitialized) refresh.isEnabled = !retired
    }

    private fun text(value: String, size: Float, bold: Boolean = false): TextView = TextView(this).apply {
        text = value
        textSize = size
        gravity = Gravity.START
        setTextColor(ContextCompat.getColor(this@AgentCatalogActivity, R.color.collie_foreground))
        setPadding(0, dp(6), 0, dp(6))
        if (bold) setTypeface(typeface, Typeface.BOLD)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val EXTRA_HOST = "host"
        private const val EXTRA_SESSION = "session"

        fun intent(context: Context, scope: Scope = Scope()): Intent = Intent(context, AgentCatalogActivity::class.java).apply {
            putExtra(EXTRA_HOST, scope.host)
            putExtra(EXTRA_SESSION, scope.session)
        }
    }
}
