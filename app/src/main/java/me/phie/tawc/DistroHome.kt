package me.phie.tawc

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Menu
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import me.phie.tawc.codync.AgentsPane
import me.phie.tawc.codync.ChatsPane
import me.phie.tawc.codync.CodyncHostConfig
import me.phie.tawc.codync.CodyncHostStatus
import me.phie.tawc.codync.CodyncHostSupervisor
import me.phie.tawc.codync.SettingsTabPane
import me.phie.tawc.codync.WorkflowsPane
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.install.Installation
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.launcher.AppsPane
import me.phie.tawc.ops.LogScreenActivity
import me.phie.tawc.terminal.TerminalPane
import me.phie.tawc.terminal.TerminalSessions
import me.phie.tawc.terminal.TerminalTabBar
import me.phie.tawc.ui.paneTopRowHeightPx
import me.phie.tawc.ui.primaryButton
import me.phie.tawc.ui.tawcCard
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp

/**
 * A READY distro's home: the [TerminalTabBar] over either the apps tab
 * ([AppsPane]) or the terminal ([TerminalPane], tawcroot only — other
 * methods get just the title). Owns which tab is selected (in memory only; the
 * activity carries it across recreation) and the terminal tab policy
 * (notes/terminal.md "Lifecycle"):
 *
 * - a new tab is always selected; selecting a terminal pops the IME,
 *   selecting apps drops it unless the search field has focus;
 * - a terminal going away (exit or ×) while selected selects its right
 *   neighbour, else its left; the last one closes the app
 *   ([Host.onLastSelectedTerminalClosed]); while apps or another tab is
 *   selected the selection stays.
 */
internal class DistroHome(
    private val activity: AppCompatActivity,
    inst: Installation,
    method: TawcrootMethod?,
    private val host: Host,
) : TerminalPane.Host {

    interface Host {
        fun openDrawer()
        fun showMenu(anchor: View)
        /** Start the `.desktop` editor for result. */
        fun openEditor(intent: Intent)
        fun openTaskManager()
        fun openDistroSettings(installId: String)
        /** Grid scrolled; hide the FAB going down, show it going up. */
        fun onGridScrolled(down: Boolean)
        /** The selected tab changed (FAB, bar styling). */
        fun onSelectionChanged()
        /** The selected terminal went away and no other was left. */
        fun onLastSelectedTerminalClosed()
    }

    val installId = inst.id

    private val bar = TerminalTabBar(activity, DistroRegistry.displayLabel(inst))
    val apps: AppsPane
    private val terminal: TerminalPane?

    /** Shown session, null for the apps tab. */
    private var selected: TerminalSession? = null

    /** Selected terminal tab index, or [TerminalTabBar.APPS]. */
    val selectedIndex: Int
        get() = selected?.let { s -> sessions().indexOfFirst { it === s } } ?: TerminalTabBar.APPS

    val canOpenTerminal: Boolean get() = terminal != null

    /** The tab bar's fill, for the status band above it. */
    val barColor: Int get() = bar.barColor

    val view: LinearLayout
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bottomNav: BottomNavigationView
    private val chatsPane: ChatsPane
    private val agentsPane: AgentsPane
    private val workflowsPane: WorkflowsPane
    private val settingsPane: SettingsTabPane
    private val workspaceHome: ScrollView

    private companion object {
        const val NAV_CHATS = 1
        const val NAV_AGENTS = 2
        const val NAV_WORKSPACE = 3
        const val NAV_WORKFLOWS = 4
        const val NAV_SETTINGS = 5
    }

    init {
        view = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        bar.apply {
            onAppsSelected = { selectApps() }
            onTabSelected = { selectTerminal(it) }
            onTabCloseClicked = { closeTab(it) }
            onNewTabClicked = { openTerminal() }
            onDrawerClicked = { host.openDrawer() }
            onMenuClicked = { host.showMenu(it) }
        }
        view.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, activity.paneTopRowHeightPx()))

        val body = FrameLayout(activity)
        apps = AppsPane(activity, inst, object : AppsPane.Host {
            override fun openEditor(intent: Intent) = host.openEditor(intent)
            override fun onGridScrolled(down: Boolean) = host.onGridScrolled(down)
        })
        apps.view.visibility = View.GONE
        body.addView(apps.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        lateinit var hostStatusText: TextView
        val hostBtnContainer = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }

        workspaceHome = ScrollView(activity).apply {
            visibility = View.GONE
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
            }

            // Active distribution card
            val distroCard = activity.tawcCard().apply {
                val cardBody = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, pad, pad, pad)
                }
                cardBody.addView(TextView(activity).apply {
                    text = DistroRegistry.displayLabel(inst)
                    textSize = 20f
                    setTypeface(typeface, Typeface.BOLD)
                }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
                cardBody.addView(TextView(activity).apply {
                    text = "${inst.distro} • ${inst.arch} • ${inst.method}"
                    alpha = 0.75f
                }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))
                cardBody.addView(activity.tonalButton("Distro Settings") {
                    host.openDistroSettings(inst.id)
                }, verticalLp(MATCH_PARENT, WRAP_CONTENT))
                addView(cardBody)
            }
            container.addView(distroCard, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))

            // Codync Host Supervisor card
            val codyncCard = activity.tawcCard().apply {
                val cardBody = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, pad, pad, pad)
                }
                cardBody.addView(TextView(activity).apply {
                    text = "Codync Agent Host"
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 4))
                hostStatusText = TextView(activity).apply {
                    textSize = 13f
                    alpha = 0.8f
                }
                cardBody.addView(hostStatusText, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
                cardBody.addView(hostBtnContainer, verticalLp(MATCH_PARENT, WRAP_CONTENT))
                addView(cardBody)
            }
            container.addView(codyncCard, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))

            // Workspace actions
            if (method != null) {
                container.addView(activity.primaryButton("Open Terminal") {
                    openTerminal()
                }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
            }
            container.addView(activity.tonalButton("Task Manager") {
                host.openTaskManager()
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
            container.addView(activity.tonalButton("Applications") {
                workspaceHome.visibility = View.GONE
                apps.view.visibility = View.VISIBLE
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT))

            addView(container, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        body.addView(workspaceHome, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        lateinit var selectBottomTab: (Int) -> Unit
        chatsPane = ChatsPane(activity) { selectBottomTab(NAV_WORKSPACE) }
        agentsPane = AgentsPane(activity) { selectBottomTab(NAV_WORKSPACE) }
        workflowsPane = WorkflowsPane(activity) { selectBottomTab(NAV_WORKSPACE) }
        settingsPane = SettingsTabPane(activity, inst)

        agentsPane.view.visibility = View.GONE
        workflowsPane.view.visibility = View.GONE
        settingsPane.view.visibility = View.GONE

        body.addView(chatsPane.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        body.addView(agentsPane.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        body.addView(workflowsPane.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        body.addView(settingsPane.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        terminal = method?.let { TerminalPane(activity, inst.id, it, this) }
        terminal?.let {
            it.view.visibility = View.GONE
            body.addView(it.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            val running = sessions()
            it.adopt(running)
            running.forEachIndexed { i, s -> bar.addTab(it.labelFor(s, i)) }
        }
        view.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        bottomNav = BottomNavigationView(activity).apply {
            setBackgroundColor(activity.getColor(R.color.tawc_card_bg))
            itemIconTintList = ColorStateList.valueOf(activity.getColor(R.color.tawc_accent))
            itemTextColor = ColorStateList.valueOf(activity.getColor(R.color.tawc_on_tonal))
            labelVisibilityMode = BottomNavigationView.LABEL_VISIBILITY_LABELED
            menu.add(Menu.NONE, NAV_CHATS, 1, "Chats").setIcon(android.R.drawable.ic_dialog_email)
            menu.add(Menu.NONE, NAV_AGENTS, 2, "Agents").setIcon(android.R.drawable.ic_menu_manage)
            menu.add(Menu.NONE, NAV_WORKSPACE, 3, "Workspace").setIcon(android.R.drawable.ic_menu_agenda)
            menu.add(Menu.NONE, NAV_WORKFLOWS, 4, "Workflows").setIcon(android.R.drawable.ic_menu_sort_by_size)
            menu.add(Menu.NONE, NAV_SETTINGS, 5, "Settings").setIcon(android.R.drawable.ic_menu_preferences)
        }

        selectBottomTab = { itemId ->
            chatsPane.view.visibility = if (itemId == NAV_CHATS) View.VISIBLE else View.GONE
            agentsPane.view.visibility = if (itemId == NAV_AGENTS) View.VISIBLE else View.GONE
            workspaceHome.visibility = if (itemId == NAV_WORKSPACE) View.VISIBLE else View.GONE
            workflowsPane.view.visibility = if (itemId == NAV_WORKFLOWS) View.VISIBLE else View.GONE
            settingsPane.view.visibility = if (itemId == NAV_SETTINGS) View.VISIBLE else View.GONE
            apps.view.visibility = View.GONE
            if (bottomNav.selectedItemId != itemId) bottomNav.selectedItemId = itemId
        }

        bottomNav.setOnItemSelectedListener { item ->
            selectBottomTab(item.itemId)
            true
        }
        view.addView(bottomNav, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        uiScope.launch {
            CodyncHostSupervisor.status.collectLatest { st ->
                val cfg = CodyncHostConfig.load(activity)
                val err = CodyncHostSupervisor.lastError.value
                hostStatusText.text = buildString {
                    append("Status: ").append(st.name).append(" • ").append(cfg.baseUrl)
                    if (!err.isNullOrBlank() && st == CodyncHostStatus.ERROR) append("\n").append(err)
                }
                hostBtnContainer.removeAllViews()
                if (st == CodyncHostStatus.STOPPED || st == CodyncHostStatus.ERROR) {
                    hostBtnContainer.addView(activity.primaryButton("Start Host") {
                        CodyncHostSupervisor.start(activity, CodyncHostConfig.load(activity))
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                } else {
                    hostBtnContainer.addView(activity.tonalButton("Stop Host") {
                        CodyncHostSupervisor.stop(activity)
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = pad / 2 })
                    hostBtnContainer.addView(activity.tonalButton("Host Logs") {
                        activity.startActivity(LogScreenActivity.intentFor(activity, "codync-host"))
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }
            }
        }

        bar.visibility = View.GONE
        bar.setSelected(TerminalTabBar.APPS)
    }

    private fun sessions(): List<TerminalSession> = TerminalSessions.list(installId)

    fun onResume() {
        apps.onResume()
        terminal?.onResume()
    }

    /** Stop driving the views; shells keep running detached. */
    fun destroy() {
        uiScope.cancel()
        chatsPane.destroy()
        agentsPane.destroy()
        workflowsPane.destroy()
        terminal?.detach()
        apps.destroy()
    }

    // ---- selection ---------------------------------------------------------

    fun selectApps() {
        bar.visibility = View.GONE
        bottomNav.visibility = View.VISIBLE
        // Coming back from a terminal: packages may have changed.
        if (selected != null) apps.rescan()
        selected = null
        terminal?.hide()
        bar.visibility = View.GONE
        bar.setSelected(TerminalTabBar.APPS)
        if (!apps.searchHasFocus) {
            // Before hiding the terminal, so its focus doesn't fall to
            // the search field.
            apps.unfocus()
            activity.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
        }
        terminal?.view?.visibility = View.GONE
        host.onSelectionChanged()
    }

    /** Show terminal tab [index] and pop the IME; false if there is none. */
    fun selectTerminal(index: Int): Boolean {
        bar.visibility = View.VISIBLE
        bottomNav.visibility = View.GONE
        val pane = terminal ?: return false
        val session = sessions().getOrNull(index) ?: return false
        selected = session
        bar.setSelected(index)
        pane.view.visibility = View.VISIBLE
        apps.view.visibility = View.GONE
        pane.show(session)
        host.onSelectionChanged()
        return true
    }

    /** New tab running [command] (null: a plain shell), selected. */
    fun openTerminal(command: TerminalPane.CommandTab? = null) {
        val pane = terminal ?: return
        val session = pane.spawn(command) ?: return // toast shown
        TerminalSessions.add(installId, session)
        val index = sessions().size - 1
        bar.addTab(pane.labelFor(session, index))
        selectTerminal(index)
    }

    /** Hang up every terminal tab and select apps. */
    fun closeAll() {
        val closed = TerminalSessions.removeAll(installId)
        // Dropped from the registry first, so their exits find no tab.
        for (i in closed.indices.reversed()) bar.removeTab(i)
        TerminalSessions.hangUp(closed)
        selectApps()
    }

    private fun closeTab(index: Int) {
        val session = sessions().getOrNull(index) ?: return
        if (session.isRunning && session.pid > 0) {
            // The exit lands back in onSessionExited, which removes the
            // tab.
            session.finishIfRunning()
        } else {
            // Already-dead shell (race window before onSessionFinished,
            // or a never-started session): drop the tab directly.
            onSessionExited(session)
        }
    }

    // ---- TerminalPane.Host -------------------------------------------------

    override fun onSessionExited(session: TerminalSession) {
        val index = sessions().indexOfFirst { it === session }
        if (index < 0) return
        TerminalSessions.remove(installId, session)
        bar.removeTab(index)
        onTitlesChanged()
        if (session !== selected) {
            // Indices shifted under the unchanged selection; restyle
            // (the last tab going drops the bar's dark palette).
            bar.setSelected(selectedIndex)
            host.onSelectionChanged()
            return
        }
        selected = null
        val left = sessions()
        if (left.isEmpty()) {
            // Like closing the last desktop terminal window.
            host.onLastSelectedTerminalClosed()
        } else {
            selectTerminal(minOf(index, left.size - 1))
        }
    }

    /** Reapply every tab's label (index-derived labels shift on close). */
    override fun onTitlesChanged() {
        val pane = terminal ?: return
        sessions().forEachIndexed { i, s -> bar.setLabel(i, pane.labelFor(s, i)) }
    }
}
