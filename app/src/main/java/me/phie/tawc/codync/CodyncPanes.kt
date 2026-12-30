package me.phie.tawc.codync

import android.content.Intent
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.SettingsActivity
import me.phie.tawc.install.DistroInfoActivity
import me.phie.tawc.install.InstallActivity
import me.phie.tawc.install.Installation
import me.phie.tawc.ops.LogScreenActivity
import me.phie.tawc.ops.OperationsRegistry
import me.phie.tawc.ui.primaryButton
import me.phie.tawc.ui.tawcCard
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp
import org.json.JSONArray
import org.json.JSONObject

/**
 * Shared header + host-status card + loading/empty/error helper for Codync tabs.
 */
internal abstract class BaseCodyncPane(
    protected val activity: AppCompatActivity,
    private val title: String,
    private val subtitle: String,
    private val onOpenWorkspace: () -> Unit,
) {
    protected val pad = (16 * activity.resources.displayMetrics.density).toInt()
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val view: ScrollView
    protected val bodyColumn: LinearLayout
    private val statusText: TextView
    private val hostActionRow: LinearLayout

    init {
        bodyColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        bodyColumn.addView(TextView(activity).apply {
            text = title
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 4))

        bodyColumn.addView(TextView(activity).apply {
            text = subtitle
            textSize = 13f
            alpha = 0.75f
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))

        statusText = TextView(activity).apply { textSize = 13f }
        hostActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val statusCard = activity.tawcCard().apply {
            val inner = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
            }
            inner.addView(statusText, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
            inner.addView(hostActionRow, verticalLp(MATCH_PARENT, WRAP_CONTENT))
            addView(inner)
        }
        bodyColumn.addView(statusCard, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))

        view = ScrollView(activity).apply {
            addView(bodyColumn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        scope.launch {
            CodyncHostSupervisor.status.collectLatest { st ->
                renderHostStatus(st, CodyncHostSupervisor.lastError.value)
            }
        }
    }

    private fun renderHostStatus(st: CodyncHostStatus, err: String?) {
        val cfg = CodyncHostConfig.load(activity)
        val modeLabel = if (cfg.isLocal) "Ubuntu Local (${cfg.baseUrl})" else "Remote (${cfg.baseUrl})"
        statusText.text = buildString {
            append("Host: ").append(st.name).append(" • ").append(modeLabel)
            if (!err.isNullOrBlank() && st == CodyncHostStatus.ERROR) {
                append("\n").append(err)
            }
        }
        hostActionRow.removeAllViews()
        if (st == CodyncHostStatus.STOPPED || st == CodyncHostStatus.ERROR) {
            hostActionRow.addView(activity.primaryButton("Start Host") {
                CodyncHostSupervisor.start(activity, CodyncHostConfig.load(activity))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = pad / 2 })
            hostActionRow.addView(activity.tonalButton("Workspace") {
                onOpenWorkspace()
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        } else {
            hostActionRow.addView(activity.tonalButton("Refresh") {
                refresh()
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = pad / 2 })
            hostActionRow.addView(activity.tonalButton("Host Logs") {
                activity.startActivity(LogScreenActivity.intentFor(activity, "codync-host"))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        onHostStatusChanged(st)
    }

    protected open fun onHostStatusChanged(st: CodyncHostStatus) {}

    abstract fun refresh()

    open fun destroy() {
        scope.cancel()
    }
}

internal class ChatsPane(
    activity: AppCompatActivity,
    onOpenWorkspace: () -> Unit,
) : BaseCodyncPane(
    activity,
    title = "Chats",
    subtitle = "Conversations, threads, and agent discussions.",
    onOpenWorkspace = onOpenWorkspace,
) {
    private val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val messageInput = EditText(activity).apply {
        hint = "Message Codync agent…"
        setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
    }
    private val sendResult = TextView(activity).apply {
        textSize = 12f
        alpha = 0.8f
    }
    private var fetchJob: Job? = null

    init {
        val composerCard = activity.tawcCard().apply {
            val inner = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
            }
            inner.addView(messageInput, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
            inner.addView(activity.primaryButton("Send Message") {
                sendMessage()
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 4))
            inner.addView(sendResult, verticalLp(MATCH_PARENT, WRAP_CONTENT))
            addView(inner)
        }
        bodyColumn.addView(composerCard, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))
        bodyColumn.addView(listContainer, verticalLp(MATCH_PARENT, WRAP_CONTENT))
    }

    override fun onHostStatusChanged(st: CodyncHostStatus) {
        if (st == CodyncHostStatus.HEALTHY) refresh()
    }

    override fun refresh() {
        fetchJob?.cancel()
        listContainer.removeAllViews()
        val cfg = CodyncHostConfig.load(activity)
        if (CodyncHostSupervisor.status.value != CodyncHostStatus.HEALTHY) {
            listContainer.addView(emptyCard("Host is not running. Start Codync Host to load conversations."))
            return
        }
        listContainer.addView(emptyCard("Loading conversations…"))
        fetchJob = scope.launch {
            val res = CodyncApiClient.callApi(cfg, "listThreads")
            listContainer.removeAllViews()
            res.onSuccess { json ->
                val items = json.optJSONArray("threads") ?: json.optJSONArray("items") ?: JSONArray()
                if (items.length() == 0) {
                    listContainer.addView(emptyCard("No active threads yet. Send a message above to start one."))
                } else {
                    for (i in 0 until items.length()) {
                        val obj = items.optJSONObject(i) ?: continue
                        listContainer.addView(threadCard(obj), verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
                    }
                }
            }.onFailure { err ->
                listContainer.addView(emptyCard("Could not load threads: ${err.message ?: err.javaClass.simpleName}"))
            }
        }
    }

    private fun sendMessage() {
        val text = messageInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val cfg = CodyncHostConfig.load(activity)
        sendResult.text = "Sending…"
        scope.launch {
            val payload = JSONObject().put("text", text)
            CodyncApiClient.callApi(cfg, "send", payload)
                .onSuccess {
                    messageInput.setText("")
                    sendResult.text = "Sent."
                    refresh()
                }
                .onFailure { err ->
                    sendResult.text = "Failed: ${err.message ?: err.javaClass.simpleName}"
                }
        }
    }

    private fun threadCard(obj: JSONObject): View = activity.tawcCard().apply {
        val inner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val name = obj.optString("title").ifBlank { obj.optString("id", "Thread") }
        val preview = obj.optString("lastMessage").ifBlank { obj.optString("bot", "") }
        inner.addView(TextView(activity).apply {
            text = name
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 4))
        if (preview.isNotBlank()) {
            inner.addView(TextView(activity).apply {
                text = preview
                textSize = 13f
                alpha = 0.75f
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        }
        addView(inner)
    }

    private fun emptyCard(msg: String): View = activity.tawcCard().apply {
        addView(TextView(activity).apply {
            text = msg
            setPadding(pad, pad, pad, pad)
            alpha = 0.75f
        })
    }
}

internal class AgentsPane(
    activity: AppCompatActivity,
    onOpenWorkspace: () -> Unit,
) : BaseCodyncPane(
    activity,
    title = "Agents",
    subtitle = "Configured coding agents, models, and capabilities.",
    onOpenWorkspace = onOpenWorkspace,
) {
    private val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var fetchJob: Job? = null

    init {
        bodyColumn.addView(listContainer, verticalLp(MATCH_PARENT, WRAP_CONTENT))
    }

    override fun onHostStatusChanged(st: CodyncHostStatus) {
        if (st == CodyncHostStatus.HEALTHY) refresh()
    }

    override fun refresh() {
        fetchJob?.cancel()
        listContainer.removeAllViews()
        val cfg = CodyncHostConfig.load(activity)
        if (CodyncHostSupervisor.status.value != CodyncHostStatus.HEALTHY) {
            listContainer.addView(emptyCard("Host is not running. Start Codync Host to view agents."))
            return
        }
        listContainer.addView(emptyCard("Loading agents…"))
        fetchJob = scope.launch {
            val res = CodyncApiClient.callApi(cfg, "listBots")
            listContainer.removeAllViews()
            res.onSuccess { json ->
                val items = json.optJSONArray("bots") ?: json.optJSONArray("agents") ?: JSONArray()
                if (items.length() == 0) {
                    listContainer.addView(emptyCard("No agents configured on this host."))
                } else {
                    for (i in 0 until items.length()) {
                        val obj = items.optJSONObject(i) ?: continue
                        listContainer.addView(agentCard(obj), verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
                    }
                }
            }.onFailure { err ->
                listContainer.addView(emptyCard("Could not load agents: ${err.message ?: err.javaClass.simpleName}"))
            }
        }
    }

    private fun agentCard(obj: JSONObject): View = activity.tawcCard().apply {
        val inner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val name = obj.optString("name").ifBlank { obj.optString("id", "Agent") }
        val model = obj.optString("model").ifBlank { obj.optString("adapter", "default") }
        inner.addView(TextView(activity).apply {
            text = name
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 4))
        inner.addView(TextView(activity).apply {
            text = "Model: $model"
            textSize = 13f
            alpha = 0.75f
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        addView(inner)
    }

    private fun emptyCard(msg: String): View = activity.tawcCard().apply {
        addView(TextView(activity).apply {
            text = msg
            setPadding(pad, pad, pad, pad)
            alpha = 0.75f
        })
    }
}

internal class WorkflowsPane(
    activity: AppCompatActivity,
    onOpenWorkspace: () -> Unit,
) : BaseCodyncPane(
    activity,
    title = "Workflows",
    subtitle = "Codync automations and live TAWC operations.",
    onOpenWorkspace = onOpenWorkspace,
) {
    private val opsContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val workflowsContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var fetchJob: Job? = null

    init {
        bodyColumn.addView(TextView(activity).apply {
            text = "Active Operations"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
        bodyColumn.addView(opsContainer, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))

        bodyColumn.addView(TextView(activity).apply {
            text = "Host Workflows"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
        bodyColumn.addView(workflowsContainer, verticalLp(MATCH_PARENT, WRAP_CONTENT))

        scope.launch {
            OperationsRegistry.state.collectLatest { ops ->
                opsContainer.removeAllViews()
                if (ops.isEmpty()) {
                    opsContainer.addView(emptyCard("No active background operations."))
                } else {
                    ops.values.forEach { op ->
                        val card = activity.tawcCard().apply {
                            val inner = LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(pad, pad, pad, pad)
                            }
                            inner.addView(TextView(activity).apply {
                                text = "${op.title} (${op.progress.value.stage.name})"
                                setTypeface(typeface, Typeface.BOLD)
                            }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
                            inner.addView(activity.tonalButton("View Log") {
                                activity.startActivity(LogScreenActivity.intentFor(activity, op.id))
                            }, verticalLp(MATCH_PARENT, WRAP_CONTENT))
                            addView(inner)
                        }
                        opsContainer.addView(card, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
                    }
                }
            }
        }
    }

    override fun onHostStatusChanged(st: CodyncHostStatus) {
        if (st == CodyncHostStatus.HEALTHY) refresh()
    }

    override fun refresh() {
        fetchJob?.cancel()
        workflowsContainer.removeAllViews()
        val cfg = CodyncHostConfig.load(activity)
        if (CodyncHostSupervisor.status.value != CodyncHostStatus.HEALTHY) {
            workflowsContainer.addView(emptyCard("Start Codync Host to view configured workflows."))
            return
        }
        workflowsContainer.addView(emptyCard("Loading workflows…"))
        fetchJob = scope.launch {
            val res = CodyncApiClient.callApi(cfg, "listWorkflows")
            workflowsContainer.removeAllViews()
            res.onSuccess { json ->
                val items = json.optJSONArray("workflows") ?: json.optJSONArray("items") ?: JSONArray()
                if (items.length() == 0) {
                    workflowsContainer.addView(emptyCard("No workflows configured on this host."))
                } else {
                    for (i in 0 until items.length()) {
                        val obj = items.optJSONObject(i) ?: continue
                        val name = obj.optString("name").ifBlank { obj.optString("id", "Workflow") }
                        workflowsContainer.addView(emptyCard(name), verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
                    }
                }
            }.onFailure { err ->
                workflowsContainer.addView(emptyCard("Could not load workflows: ${err.message ?: err.javaClass.simpleName}"))
            }
        }
    }

    private fun emptyCard(msg: String): View = activity.tawcCard().apply {
        addView(TextView(activity).apply {
            text = msg
            setPadding(pad, pad, pad, pad)
            alpha = 0.75f
        })
    }
}

internal class SettingsTabPane(
    private val activity: AppCompatActivity,
    private val inst: Installation,
) {
    private val pad = (16 * activity.resources.displayMetrics.density).toInt()
    val view: ScrollView

    init {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        column.addView(TextView(activity).apply {
            text = activity.getString(R.string.title_settings)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))

        // Codync Host Connection card
        val cfg = CodyncHostConfig.load(activity)
        val remoteInput = EditText(activity).apply {
            hint = "https://your-codync-host:8787"
            setText(cfg.remoteBaseUrl.orEmpty())
            visibility = if (cfg.isLocal) View.GONE else View.VISIBLE
        }
        val localRb = RadioButton(activity).apply {
            id = View.generateViewId()
            text = "Local Ubuntu Host (127.0.0.1:${cfg.port})"
            isChecked = cfg.isLocal
        }
        val remoteRb = RadioButton(activity).apply {
            id = View.generateViewId()
            text = "Remote Codync Host"
            isChecked = !cfg.isLocal
        }
        val group = RadioGroup(activity).apply {
            addView(localRb)
            addView(remoteRb)
            setOnCheckedChangeListener { _, checkedId ->
                remoteInput.visibility = if (checkedId == remoteRb.id) View.VISIBLE else View.GONE
            }
        }
        val saveStatus = TextView(activity).apply {
            textSize = 12f
            alpha = 0.75f
        }

        val hostCard = activity.tawcCard().apply {
            val inner = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
            }
            inner.addView(TextView(activity).apply {
                text = "Codync Host Connection"
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
            inner.addView(group, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
            inner.addView(remoteInput, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
            inner.addView(activity.primaryButton("Save Host Config") {
                val updated = CodyncHostConfig(
                    isLocal = localRb.isChecked,
                    port = cfg.port,
                    remoteBaseUrl = remoteInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                )
                updated.save(activity)
                saveStatus.text = "Saved (${updated.baseUrl})"
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 4))
            inner.addView(saveStatus, verticalLp(MATCH_PARENT, WRAP_CONTENT))
            addView(inner)
        }
        column.addView(hostCard, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))

        // TAWC Settings & Distro Management
        column.addView(activity.tonalButton("Graphics, Input & Distro Settings") {
            activity.startActivity(
                Intent(activity, SettingsActivity::class.java)
                    .putExtra(SettingsActivity.EXTRA_ID, inst.id),
            )
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))

        column.addView(activity.tonalButton("Distribution Details (${inst.distro})") {
            activity.startActivity(
                Intent(activity, DistroInfoActivity::class.java)
                    .putExtra(DistroInfoActivity.EXTRA_ID, inst.id),
            )
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))

        column.addView(activity.tonalButton("Install Another Distribution") {
            activity.startActivity(Intent(activity, InstallActivity::class.java))
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT))

        view = ScrollView(activity).apply {
            addView(column, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }
}
