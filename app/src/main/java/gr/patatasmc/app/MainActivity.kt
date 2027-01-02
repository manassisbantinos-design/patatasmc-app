package gr.patatasmc.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Toast
import java.io.File
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import gr.patatasmc.app.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    // All versions the official Leaf API listed on 2026-12-24 (26.3..1.21.4),
    // so the picker is complete immediately/offline; live fetch replaces it
    // with whatever the API returns then, supported and unsupported alike.
    private var leafVersions: List<LeafVersion> = listOf(
        LeafVersion("26.3", 25, true),
        LeafVersion("26.2", 25, true),
        LeafVersion("26.1.2", 25, false),
        LeafVersion("1.21.11", 21, true),
        LeafVersion("1.21.8", 21, false),
        LeafVersion("1.21.7", 21, false),
        LeafVersion("1.21.6", 21, false),
        LeafVersion("1.21.5", 21, false),
        LeafVersion("1.21.4", 21, false)
    )
    private var device: DeviceInfo? = null
    private var openClaimWhenReady: Boolean = false
    private var lastOpenedClaimUrl: String? = null
    private var easyMode: Boolean = true
    private var selectedPlugins: MutableSet<String> = mutableSetOf()
    private var selectedMods: MutableSet<String> = mutableSetOf()
    // Log follow state: true only while the console sits at the bottom
    // (and the Auto-scroll toggle is on). Scrolling up to read old logs
    // pauses following, so new lines never yank the view back down;
    // the Jump-to-bottom button (or scrolling back down) resumes it.
    // Robust pause (0.1.13/14 phone regression: checkbox unticked yet
    // new lines still pulled the view down):
    //  - every pause bumps logScrollGeneration, so a fullScroll posted
    //    by an earlier line is cancelled instead of firing after the
    //    user has scrolled up (burst logs queue many posts);
    //  - touching/dragging the logs pauses immediately, before any
    //    scroll-change event;
    //  - while paused, appends restore the exact pre-append scrollY
    //    if layout/selection moved it (the console text is also no
    //    longer focusable/selectable, which used to requestRectangle
    //    OnScreen and drag both ScrollViews to the newest line).
    private var logFollowBottom: Boolean = true
    private var unseenLogLines: Int = 0
    private var programmaticLogScroll: Boolean = false
    private var logScrollGeneration: Int = 0
    private var logUserTouching: Boolean = false
    private var logTouchStartRawY: Float = 0f
    private var logTouchInConsole: Boolean = false
    private var lastConsoleScrollChangeAt: Long = 0L
    private var suppressVersionSelection: Boolean = false
    private var ramSeekTouching: Boolean = false
    // User's chosen RAM, preserved across free-RAM dips: the slider
    // display clamps to current free RAM, but a clamp must not become
    // the new choice (dip to the max then recovery used to jump the
    // slider to ALL free RAM untouched). ramFollowMax only when the
    // user deliberately drags to the max (max-max follows free RAM).
    private var ramWantedMb: Int = 0
    private var ramFollowMax: Boolean = false
    private var statsTick: Int = 0
    private var publicIpShown: String? = null
    private var portForwardExtra: String = ""
    private var importInProgress: Boolean = false
    private val statsHandler = Handler(Looper.getMainLooper())
    private val statsRunnable = object : Runnable {
        override fun run() {
            if (!easyMode) {
                binding.liveStatsText.text = ServerEngine.liveStats()
                // Dynamic RAM: free RAM changes as apps come/go, so
                // the slider max (= ALL free RAM) and OOM warning
                // follow it live instead of freezing at app open
                // (phone: slider max 1084 while 1305 MB was free).
                refreshRamDynamic()
                if (++statsTick % 5 == 0) updatePortForwardText()
            }
            statsHandler.postDelayed(this, 1000)
        }
    }

    private val stateListener: (ServerEngine.State) -> Unit = { state ->
        runOnUiThread { renderState(state) }
    }
    /** Pause following NOW and cancel any queued follow-scroll.
     *  The Auto-scroll CHECKBOX is the only thing that toggles
     *  auto-scroll (phone report 2026-12-25: touching/scrolling the
     *  logs kept flipping it). Scrolling up only suspends following
     *  while reading; the checkbox stays exactly as the user set it,
     *  and following resumes at the bottom only if it is ticked. */
    private fun pauseLogFollowing() {
        if (logFollowBottom) logFollowBottom = false
        logScrollGeneration++
    }

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread {
            if (!::binding.isInitialized) return@runOnUiThread
            // Capture BEFORE appending: after the append the view is
            // technically "not at the bottom" until we scroll, and
            // that must not count as the user scrolling up. A finger
            // on the logs always wins over following.
            val follow = logFollowBottom && binding.autoScrollCheck.isChecked &&
                !logUserTouching && isConsoleAtBottom()
            val generation = logScrollGeneration
            val scrollXBefore = binding.consoleScroll.scrollX
            var scrollYBefore = binding.consoleScroll.scrollY
            var trimmedLogs = false
            binding.consoleText.append(line + "\n")
            // Keep the log view bounded; old lines stay scrollable.
            // Trimming removes height ABOVE the viewport, so when the
            // user is reading old logs, shift the target scrollY up by
            // the removed height or the text under their eyes jumps.
            if (binding.consoleText.text.length > 120_000) {
                val full = binding.consoleText.text
                val keepFrom = full.length - 80_000
                val removedPx = if (follow) 0 else removedLogHeightPx(keepFrom)
                binding.consoleText.text = full.takeLast(80_000)
                trimmedLogs = removedPx > 0
                if (!follow && removedPx > 0)
                    scrollYBefore = (scrollYBefore - removedPx).coerceAtLeast(0)
            }
            if (follow) {
                unseenLogLines = 0
                binding.consoleScroll.post {
                    // Re-check at fire time: if the user scrolled up
                    // (or unticked Auto-scroll) after this post was
                    // queued, the generation/flags changed and this
                    // must NOT yank the view back to the bottom.
                    if (generation == logScrollGeneration && logFollowBottom &&
                        binding.autoScrollCheck.isChecked && !logUserTouching) {
                        programmaticLogScroll = true
                        binding.consoleScroll.fullScroll(android.view.View.FOCUS_DOWN)
                        programmaticLogScroll = false
                    }
                    updateConsoleScrollbar()
                    updateJumpToBottomButton()
                }
            } else {
                // User is reading old logs (or auto-scroll is off):
                // stay exactly where they are, just offer the jump.
                // If appending/layout moved scrollY down anyway and
                // the user is not touching/flinging, restore the
                // pre-append position -- paused means paused.
                if (!isConsoleAtBottom()) unseenLogLines++
                binding.consoleScroll.post {
                    // Restore ONLY after a trim (the one append that
                    // can move the reading position, either way).
                    // Restoring after every append fought the user's
                    // own drag/fling with a stale pre-append scrollY
                    // and yanked the logs up (phone 2026-12-25).
                    // Generation + recent-scroll guards: if the user
                    // scrolled since this post was queued, it is
                    // stale and must not move the view at all.
                    if (trimmedLogs && generation == logScrollGeneration &&
                        !logFollowBottom && !logUserTouching &&
                        System.currentTimeMillis() - lastConsoleScrollChangeAt > 250 &&
                        kotlin.math.abs(binding.consoleScroll.scrollY - scrollYBefore) > 2) {
                        programmaticLogScroll = true
                        binding.consoleScroll.scrollTo(scrollXBefore, scrollYBefore)
                        programmaticLogScroll = false
                    }
                    updateConsoleScrollbar()
                    updateJumpToBottomButton()
                }
            }
        }
    }

    /** True when the console viewport is at (or within ~32dp of) the
     *  newest line, or the content is shorter than the viewport. */
    private fun isConsoleAtBottom(): Boolean {
        if (!::binding.isInitialized) return true
        val contentH = binding.consoleHScroll.height
        val viewportH = binding.consoleScroll.height
        if (contentH <= viewportH) return true
        val threshold = (32 * resources.displayMetrics.density).toInt()
        return contentH - viewportH - binding.consoleScroll.scrollY <= threshold
    }

    /** Pixel height of the first [charCount] chars of the console text,
     *  used to keep the reading position stable when old lines trim. */
    private fun removedLogHeightPx(charCount: Int): Int {
        val layout = binding.consoleText.layout ?: return 0
        val offset = charCount.coerceIn(0, binding.consoleText.text.length)
        val line = layout.getLineForOffset(offset)
        return layout.getLineTop(line)
    }

    private fun updateJumpToBottomButton() {
        if (!::binding.isInitialized) return
        val show = !logFollowBottom && !isConsoleAtBottom()
        binding.jumpToBottomButton.visibility =
            if (show) android.view.View.VISIBLE else android.view.View.GONE
        if (show) {
            binding.jumpToBottomButton.text = if (unseenLogLines > 0)
                "↓ Jump to bottom ($unseenLogLines new)"
            else "↓ Jump to bottom"
        }
    }

    /** Jump to the newest line once. Following afterwards only if
     *  the Auto-scroll checkbox is ticked -- this button (like any
     *  touch) never flips the checkbox itself. */
    private fun jumpLogsToBottom() {
        logFollowBottom = binding.autoScrollCheck.isChecked
        unseenLogLines = 0
        val generation = ++logScrollGeneration
        binding.consoleScroll.post {
            if (generation == logScrollGeneration) {
                programmaticLogScroll = true
                binding.consoleScroll.fullScroll(android.view.View.FOCUS_DOWN)
                programmaticLogScroll = false
            }
            updateConsoleScrollbar()
            updateJumpToBottomButton()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val saved = Prefs.load(this)
        selectedPlugins = saved.plugins.toMutableSet()
        selectedMods = saved.mods.toMutableSet()
        binding.nameInput.setText(saved.name)
        binding.bedrockSwitch.isChecked = saved.bedrock
        binding.tunnelSwitch.isChecked = saved.tunnel
        binding.crackedSwitch.isChecked = saved.cracked
        binding.whitelistSwitch.isChecked = saved.whitelist
        binding.autoRestartSwitch.isChecked = saved.autoRestart
        binding.voiceSwitch.isChecked = saved.voiceChat
        binding.squaremapSwitch.isChecked = saved.squaremap
        binding.dashboardSwitch.isChecked = saved.webDashboard
        binding.autoSleepSwitch.isChecked = saved.autoSleepMinutes > 0
        binding.portForwardSwitch.isChecked = saved.portForward
        binding.boostAutoTpsSwitch.isChecked = saved.boostAutoTpsView
        binding.boostEntitiesSwitch.isChecked = saved.boostEntities
        binding.boostRedstoneSwitch.isChecked = saved.boostRedstone
        binding.boostHoppersSwitch.isChecked = saved.boostHoppers
        binding.boostVillagersSwitch.isChecked = saved.boostVillagers
        binding.boostAntiXrayOffSwitch.isChecked = saved.boostAntiXrayOff
        binding.boostExplosionsSwitch.isChecked = saved.boostExplosions
        binding.boostAutosaveSwitch.isChecked = saved.boostAutosaveLighting
        binding.boostNetworkSwitch.isChecked = saved.boostNetworkCompression
        binding.boostFerriteSwitch.isChecked = saved.boostFerriteCore
        binding.boostLithiumSwitch.isChecked = saved.boostLithium
        binding.boostKryptonSwitch.isChecked = saved.boostKrypton
        binding.boostFastNoiseSwitch.isChecked = saved.boostFastNoise
        binding.tunnelSwitch.isEnabled = !saved.portForward

        binding.engineSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            Engine.entries.map { it.label }
        )
        binding.engineSpinner.setSelection(saved.engine.ordinal)
        updateBoostVisibility(saved.engine)
        binding.engineSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: android.view.View?, position: Int, id: Long
                ) {
                    updateBoostVisibility(Engine.entries[position])
                }
                override fun onNothingSelected(
                    parent: android.widget.AdapterView<*>?) {}
            }
        // Fresh install defaults to latest supported Leaf. A version
        // already saved on this phone is ALWAYS kept on re-entry,
        // even if upstream now marks it unsupported (e.g. 26.1.2):
        // silently migrating it would force new downloads and
        // upgrade the saved world without the user choosing it.
        setVersionAdapter(resolveInitialVersion(saved.mcVersion))
        binding.versionSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: android.view.View?, position: Int, id: Long
                ) {
                    if (suppressVersionSelection) return
                    leafVersions.getOrNull(position)?.let {
                        Prefs.saveMcVersionExplicit(
                            this@MainActivity, it.id, it.javaMinimum)
                    }
                }
                override fun onNothingSelected(
                    parent: android.widget.AdapterView<*>?) {}
            }

        refreshDevice(saved)
        fetchLeafVersions(saved.mcVersion)

        binding.ramSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    ramWantedMb = ramMb()
                    ramFollowMax = device?.let { ramWantedMb >= it.maxServerRamMb - 1 } ?: false
                }
                updateRamLabel()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { ramSeekTouching = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                ramSeekTouching = false
                refreshRamDynamic()
            }
        })
        binding.coresSeek.setOnSeekBarChangeListener(simpleSeek { updateCoresLabel() })
        binding.viewDistanceSeek.setOnSeekBarChangeListener(
            simpleSeek { updateDistanceLabels() })
        binding.simulationDistanceSeek.setOnSeekBarChangeListener(
            simpleSeek { updateDistanceLabels() })
        binding.chunkyRadiusSeek.setOnSeekBarChangeListener(
            simpleSeek { updateDistanceLabels() })
        binding.chunkyButton.setOnClickListener { onChunkyClicked() }

        easyMode = getSharedPreferences("patatasmc", MODE_PRIVATE)
            .getBoolean("easyMode", true)
        binding.easyButton.setOnClickListener { setMode(true) }
        binding.advancedButton.setOnClickListener { setMode(false) }
        setMode(easyMode)
        binding.pluginsButton.setOnClickListener { showPluginsDialog() }
        binding.modsButton.setOnClickListener { showModsDialog() }
        binding.modpackButton.setOnClickListener { searchModpack() }
        binding.dashboardButton.setOnClickListener { openDashboard() }
        binding.pluginSearchButton.setOnClickListener {
            when (Engine.entries[binding.engineSpinner.selectedItemPosition]) {
                Engine.FABRIC, Engine.NEOFORGE -> searchCustomMod()
                else -> searchCustomPlugin()
            }
        }
        binding.pluginSearchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                binding.pluginSearchButton.performClick(); true
            } else false
        }
        binding.backupButton.setOnClickListener { showBackupsDialog() }
        binding.saveSlotsButton.setOnClickListener { showSaveSlotsDialog(simple = false) }
        binding.easySavesButton.setOnClickListener { showSaveSlotsDialog(simple = true) }
        binding.importWorldButton.setOnClickListener { showImportWorldDialog() }
        binding.filesButton.setOnClickListener { showFilesDialog(Paths.serverDir(this)) }
        binding.playersButton.setOnClickListener { showPlayersDialog() }
        binding.feedbackButton.setOnClickListener { showFeedbackDialog() }
        binding.startButton.setOnClickListener { onStartClicked() }
        binding.stopButton.setOnClickListener {
            // ONE stop path only, through the foreground service
            // (which calls ServerEngine.stop). Calling both used to
            // be harmless; now a second stop() means force-kill, so
            // a double call would skip the graceful world save.
            val stopping = ServerEngine.state.phase ==
                ServerEngine.Phase.STOPPING
            ServerService.stop(this)
            toast(if (stopping) "Force stopping server + Playit…"
                else "Stopping… press Stop again to force-kill")
        }
        binding.portForwardSwitch.setOnCheckedChangeListener { _, checked ->
            binding.tunnelSwitch.isEnabled = !checked
            updatePortForwardText()
            if (checked) toast("Port-forwarding mode: no tunnel, " +
                "forward 25565 TCP + 19132 UDP and TCP to this phone")
        }
        binding.copyJavaButton.setOnClickListener {
            copyLanAddress(PortForward.JAVA_PORT, "Java")
        }
        binding.copyBedrockButton.setOnClickListener {
            copyLanAddress(PortForward.BEDROCK_PORT, "Bedrock")
        }
        binding.upnpButton.setOnClickListener { runUpnp(add = true) }
        binding.upnpRemoveButton.setOnClickListener { runUpnp(add = false) }
        binding.publicIpButton.setOnClickListener { showPublicIp() }
        updatePortForwardText()
        binding.copyButton.setOnClickListener { copyAddress() }
        binding.shareButton.setOnClickListener { shareAddress() }
        binding.claimButton.setOnClickListener {
            val state = ServerEngine.state
            // Already claimed: never restart the claim flow. Show/copy
            // the public address; only if we do not know it yet, start
            // the (already provisioned) agent so IPC can report it --
            // setup is skipped for a provisioned secret, no new claim.
            if (state.playitClaimed) {
                val address = state.playitAddress
                if (address != null && state.playitOnline) {
                    copyAddress()
                    toast("Playit connected: $address (copied)")
                } else {
                    // Claimed but agent offline (or address unknown):
                    // restart the provisioned agent; setup is skipped,
                    // no new claim link. Do not claim "connected" yet.
                    requestBatteryExemption()
                    ServerService.startPlayit(this)
                    toast(if (address != null)
                        "Reconnecting Playit tunnel… your address stays $address"
                    else "Starting Playit agent — fetching your public address…")
                }
                return@setOnClickListener
            }
            // Not claimed yet: always (re)start/keep the agent first --
            // opening a stale claim link while playitd is dead is
            // exactly the "Agent is offline" page. Agent runs even with
            // the Minecraft server stopped, under the foreground
            // service so Chrome in front cannot get it killed.
            requestBatteryExemption()
            ServerService.startPlayit(this)
            val url = ServerEngine.state.claimUrl
            if (url != null && ServerEngine.state.playitOnline) {
                lastOpenedClaimUrl = url
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                toast("Finish the free claim in the browser — agent stays online")
            } else {
                openClaimWhenReady = true
                toast("Starting Playit agent… claim page opens automatically in a few seconds")
            }
        }
        binding.commandInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                val cmd = binding.commandInput.text.toString().trim()
                if (cmd.isNotEmpty()) {
                    try {
                        ServerEngine.sendCommand(cmd)
                        binding.commandInput.text.clear()
                    } catch (e: Exception) {
                        toast(e.message ?: "Server is not running")
                    }
                }
                true
            } else false
        }

        setupConsoleScrollbar()
        ServerEngine.attachContext(this)
        ServerEngine.addListener(stateListener)
        statsHandler.post(statsRunnable)
        ServerEngine.addLogListener(logListener)
        if (ServerEngine.state.phase == ServerEngine.Phase.STOPPED) {
            ServerEngine.log("PatatasMC ready. Pick settings and press Create & Start.")
            ServerEngine.log("Keep the phone charging and on Wi-Fi for the first download.")
        }
    }

    override fun onDestroy() {
        statsHandler.removeCallbacks(statsRunnable)
        ServerEngine.removeListener(stateListener)
        ServerEngine.removeLogListener(logListener)
        super.onDestroy()
    }

    /**
     * Draggable right-edge log scrollbar (Advanced only, logs are
     * hidden in Easy). Android's built-in ScrollView scrollbar cannot
     * be dragged, so a fat 28dp track/thumb on the right edge drives
     * consoleScroll directly: drag up = old logs, drag down = newest.
     * Horizontal slide for long lines stays on the inner
     * HorizontalScrollView. ANY scroll away from the bottom (finger
     * drag on the logs, scrollbar drag, fling) pauses auto-scroll so
     * new lines do not yank the view back down while reading old
     * logs; scrolling back to the bottom, ticking Auto-scroll, or
     * the Jump-to-bottom button resumes following.
     */
    /**
     * Console touches are handled here, before any view sees them:
     * a drag that starts inside the console frame belongs to the
     * console, so the outer page ScrollView is told not to intercept
     * it (it used to steal the drag and pull the console up the
     * screen while reading logs). The inner consoleScroll /
     * consoleHScroll are descendants, not ancestors, so their own
     * vertical/horizontal scrolling still works. Touching the logs
     * only suspends following; it never flips the Auto-scroll
     * checkbox -- only pressing the checkbox does that.
     */
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (::binding.isInitialized && binding.consoleFrame.isShown) {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    val loc = IntArray(2)
                    binding.consoleFrame.getLocationOnScreen(loc)
                    logTouchInConsole =
                        event.rawX >= loc[0] &&
                        event.rawX < loc[0] + binding.consoleFrame.width &&
                        event.rawY >= loc[1] &&
                        event.rawY < loc[1] + binding.consoleFrame.height
                    if (logTouchInConsole) {
                        logUserTouching = true
                        logTouchStartRawY = event.rawY
                        (binding.root as? android.view.ViewGroup)
                            ?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (logTouchInConsole) {
                        (binding.root as? android.view.ViewGroup)
                            ?.requestDisallowInterceptTouchEvent(true)
                        val slop = android.view.ViewConfiguration.get(this)
                            .scaledTouchSlop
                        if (kotlin.math.abs(event.rawY - logTouchStartRawY) > slop) {
                            pauseLogFollowing()
                            updateJumpToBottomButton()
                        }
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (logTouchInConsole) {
                        logUserTouching = false
                        (binding.root as? android.view.ViewGroup)
                            ?.requestDisallowInterceptTouchEvent(false)
                        // Dragged back to the bottom and released:
                        // resume following only if the checkbox is on.
                        val slop = android.view.ViewConfiguration.get(this)
                            .scaledTouchSlop
                        if (binding.autoScrollCheck.isChecked &&
                            isConsoleAtBottom() &&
                            kotlin.math.abs(event.rawY - logTouchStartRawY) > slop) {
                            logFollowBottom = true
                            unseenLogLines = 0
                        }
                        logTouchInConsole = false
                        updateJumpToBottomButton()
                    }
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    /** FerriteCore/Lithium are Fabric/NeoForge mods and Krypton is
     *  Fabric-only: hide their switches on engines that cannot use
     *  them (Leaf/Pumpkin, Krypton also on NeoForge) instead of
     *  showing a less-RAM boost that does nothing there. Checked
     *  state is kept while hidden, so switching back restores it. */
    private fun updateBoostVisibility(engine: Engine) {
        val modEngine = engine == Engine.FABRIC || engine == Engine.NEOFORGE
        // Bedrock is real on Leaf/Fabric only. Keep the saved choice,
        // but never imply NeoForge/Pumpkin can do it today.
        val bedrockSupported = engine == Engine.LEAF || engine == Engine.FABRIC
        binding.bedrockSwitch.isEnabled = bedrockSupported
        binding.bedrockSwitch.alpha = if (bedrockSupported) 1f else 0.55f
        binding.bedrockSwitch.text = if (bedrockSupported)
            "Bedrock phone/Windows join too (Geyser + Floodgate)"
        else
            "Bedrock phone/Windows join too — use Leaf or Fabric"
        binding.boostFerriteSwitch.visibility =
            if (modEngine) android.view.View.VISIBLE else android.view.View.GONE
        binding.boostLithiumSwitch.visibility =
            if (modEngine) android.view.View.VISIBLE else android.view.View.GONE
        binding.boostKryptonSwitch.visibility =
            if (engine == Engine.FABRIC) android.view.View.VISIBLE
            else android.view.View.GONE
        binding.boostFastNoiseSwitch.visibility =
            if (modEngine) android.view.View.VISIBLE else android.view.View.GONE
        binding.boostsHintText.text = when (engine) {
            Engine.FABRIC ->
                "Phone performance presets, applied on every start. " +
                "FerriteCore (less RAM), Lithium, Krypton and Fast Noise install as mods. " +
                "Turn any off if a farm/mod misbehaves."
            Engine.NEOFORGE ->
                "Phone performance presets, applied on every start. " +
                "FerriteCore (less RAM) and Lithium install as mods. " +
                "Fast Noise has no NeoForge build for 26.3 yet " +
                "(NeoForge builds stop at 26.2), so it is skipped " +
                "on 26.3. Turn any off if a farm/mod misbehaves."
            Engine.PUMPKIN ->
                "Phone performance presets. Pumpkin is a Rust server: " +
                "the Leaf/mod boosts below do not apply to it."
            Engine.LEAF ->
                "Leaf performance presets, applied on every start. " +
                "Turn any off if a farm/plugin misbehaves."
        }
    }

    private fun setupConsoleScrollbar() {
        val track = binding.consoleScrollbarTrack
        val thumb = binding.consoleScrollbarThumb
        // Selectable/focusable console text requests its rectangle on
        // screen on every append, dragging the view to the newest
        // line even with Auto-scroll unticked. Logs are read-only.
        binding.consoleText.isFocusable = false
        binding.consoleText.isFocusableInTouchMode = false
        binding.consoleText.setTextIsSelectable(false)
        binding.consoleScroll.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (!programmaticLogScroll) {
                lastConsoleScrollChangeAt = System.currentTimeMillis()
                // Only user-driven movement changes follow state.
                // Moving up (scrollY shrinks) pauses immediately and
                // cancels queued follow-scrolls; reaching the bottom
                // again resumes. Layout-driven changes while paused
                // are restored by the log listener, never followed.
                when {
                    scrollY < oldScrollY -> pauseLogFollowing()
                    // Deliberately dragged back to the bottom: resume.
                    // (Not on layout-driven moves: no finger, no resume,
                    // so an append can never re-enable following.)
                    scrollY > oldScrollY && logUserTouching && isConsoleAtBottom() &&
                        binding.autoScrollCheck.isChecked -> {
                        logFollowBottom = true
                        unseenLogLines = 0
                    }
                }
            }
            updateConsoleScrollbar()
            updateJumpToBottomButton()
        }
        // Finger-on-logs handling lives in dispatchTouchEvent: the
        // old listeners on consoleText/consoleHScroll called
        // requestDisallowInterceptTouchEvent on their parents, which
        // also blocked consoleScroll itself from intercepting the
        // drag, while the outer page ScrollView could still steal
        // it and pull the whole console up the screen.
        binding.jumpToBottomButton.setOnClickListener { jumpLogsToBottom() }
        // Click (not checked-change) so programmatic syncing of the
        // checkbox from scrolling does not retrigger this.
        binding.autoScrollCheck.setOnClickListener {
            if (binding.autoScrollCheck.isChecked) jumpLogsToBottom()
            else {
                pauseLogFollowing()
                updateJumpToBottomButton()
            }
        }
        val drag = android.view.View.OnTouchListener { _, event ->
            val trackH = track.height
            if (trackH <= 0) return@OnTouchListener false
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN,
                android.view.MotionEvent.ACTION_MOVE -> {
                    logUserTouching = true
                    // event.y is relative to the touched view (thumb
                    // moves), so use rawY against the track position.
                    val loc = IntArray(2); track.getLocationOnScreen(loc)
                    val yInTrack = event.rawY - loc[1]
                    track.parent?.requestDisallowInterceptTouchEvent(true)
                    val contentH = binding.consoleHScroll.height
                    val viewportH = binding.consoleScroll.height
                    val maxScroll = (contentH - viewportH).coerceAtLeast(0)
                    if (maxScroll > 0) {
                        val thumbH = thumb.height.coerceAtLeast(1)
                        val fraction = ((yInTrack - thumbH / 2f) /
                            (trackH - thumbH).coerceAtLeast(1))
                            .coerceIn(0f, 1f)
                        // Pause BEFORE scrolling (cancels queued
                        // follow-scrolls) unless dragged to the very
                        // bottom, which resumes following.
                        if (fraction >= 0.999f) {
                            logFollowBottom = binding.autoScrollCheck.isChecked
                            unseenLogLines = 0
                        } else {
                            pauseLogFollowing()
                        }
                        binding.consoleScroll.scrollTo(
                            binding.consoleScroll.scrollX,
                            (fraction * maxScroll).toInt())
                        updateJumpToBottomButton()
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    logUserTouching = false
                    track.parent?.requestDisallowInterceptTouchEvent(false)
                    updateJumpToBottomButton()
                    true
                }
                else -> false
            }
        }
        track.setOnTouchListener(drag)
        thumb.setOnTouchListener(drag)
        binding.consoleFrame.post { updateConsoleScrollbar() }
    }

    private fun updateConsoleScrollbar() {
        if (!::binding.isInitialized) return
        val track = binding.consoleScrollbarTrack
        val thumb = binding.consoleScrollbarThumb
        val trackH = track.height
        if (trackH <= 0) return
        val contentH = binding.consoleHScroll.height
        val viewportH = binding.consoleScroll.height
        val density = resources.displayMetrics.density
        val minThumb = (48 * density).toInt()
        val thumbH = if (contentH <= viewportH || contentH <= 0) trackH
            else (trackH.toLong() * viewportH / contentH).toInt()
                .coerceIn(minThumb, trackH)
        if (thumb.layoutParams.height != thumbH) {
            thumb.layoutParams = thumb.layoutParams.apply { height = thumbH }
        }
        val maxScroll = (contentH - viewportH).coerceAtLeast(0)
        val fraction = if (maxScroll == 0) 0f
            else binding.consoleScroll.scrollY.toFloat() / maxScroll
        thumb.translationY = (trackH - thumbH) * fraction.coerceIn(0f, 1f)
    }

    private fun simpleSeek(onChange: () -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = onChange()
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    /** Easy = name + version + Play only, no Leaf/Java/RAM/logs jargon.
     *  Advanced = every option incl. slideable console logs. */
    private fun setMode(easy: Boolean) {
        easyMode = easy
        getSharedPreferences("patatasmc", MODE_PRIVATE).edit()
            .putBoolean("easyMode", easy).apply()
        binding.advancedContainer.visibility =
            if (easy) android.view.View.GONE else android.view.View.VISIBLE
        binding.guidedCard.visibility =
            if (easy) android.view.View.VISIBLE else android.view.View.GONE
        binding.easyHintText.visibility =
            if (easy) android.view.View.VISIBLE else android.view.View.GONE
        binding.deviceText.visibility =
            if (easy) android.view.View.GONE else android.view.View.VISIBLE
        binding.versionStatusText.visibility =
            if (easy) android.view.View.GONE else android.view.View.VISIBLE
        // Easy shows ONLY name + version + Play/Stop + Running/address +
        // Connect free. No Leaf/Java/RAM/device/footer jargon, no logs,
        // no feedback button -- kids just play with friends.
        binding.feedbackButton.visibility =
            if (easy) android.view.View.GONE else android.view.View.VISIBLE
        // Easy: one simple Saves button (save current / load a save).
        // Advanced has the full slot manager in its container.
        binding.easySavesButton.visibility =
            if (easy) android.view.View.VISIBLE else android.view.View.GONE
        binding.footerText.text = if (easy)
            "Keep the phone charging. Patatas Java 25 + Patatas Leaf ${PatatasFork.BUNDLED_LEAF_MC} are inside the app — no Java download. First Play may fetch small plugins/tunnel; after that everything is saved on this phone and reused."
        else
            "No account needed — everything stays on this phone. Keep the phone charging. " +
            "Bundled inside the APK: Patatas Java 25 ARM64 + Patatas Leaf ${PatatasFork.BUNDLED_LEAF_MC} (FerriteCore + boosts inside) — Java is NOT downloaded. " +
            "First start only fetches small plugins (Geyser/Floodgate/ViaVersion) and the tunnel if enabled. " +
            "Minecraft ${PatatasFork.PENDING_LEAF_MC} has no Leaf build yet, so ${PatatasFork.BUNDLED_LEAF_MC} + ViaVersion lets ${PatatasFork.PENDING_LEAF_MC} Java and Bedrock clients join. " +
            "Not an official Minecraft product. Not approved by or associated with Mojang or Microsoft."
        // The mode buttons must show which mode is ON: before, Easy always
        // looked selected (filled green) even in Advanced, so the phone
        // screenshot showed "Easy" with Leaf/Java/RAM jargon everywhere.
        val onTint = android.content.res.ColorStateList.valueOf(0xFF2E7D4F.toInt())
        val offTint = android.content.res.ColorStateList.valueOf(0xFF18211C.toInt())
        binding.easyButton.backgroundTintList = if (easy) onTint else offTint
        binding.advancedButton.backgroundTintList = if (easy) offTint else onTint
        binding.easyButton.setTextColor(if (easy) 0xFFFFFFFF.toInt() else 0xFF9FB3A8.toInt())
        binding.advancedButton.setTextColor(if (easy) 0xFF9FB3A8.toInt() else 0xFFFFFFFF.toInt())
        binding.startButton.text = if (easy) "▶ Play with friends" else "Create & Start"
        binding.stopButton.text = if (easy) "■ Stop" else "Stop"
        // Easy: big Start/Stop buttons kids cannot miss; then just
        // Running status + address above. No sliders/logs in Easy.
        val density = resources.displayMetrics.density
        val buttonHeight = ((if (easy) 80 else 64) * density).toInt()
        for (button in listOf(binding.startButton, binding.stopButton)) {
            button.layoutParams = button.layoutParams.apply { height = buttonHeight }
            button.textSize = if (easy) 19f else 15f
        }
        binding.claimButton.layoutParams = binding.claimButton.layoutParams.apply {
            height = ((if (easy) 64 else 56) * density).toInt()
        }
        binding.claimButton.textSize = if (easy) 18f else 14f
        binding.copyButton.textSize = if (easy) 16f else 14f
        binding.shareButton.textSize = if (easy) 16f else 14f
        binding.easySavesButton.textSize = 16f
        binding.statusHintText.textSize = if (easy) 14f else 13f
        binding.statusText.textSize = if (easy) 24f else 17f
        binding.addressText.textSize = if (easy) 19f else 15f
        // Claim button label is state-driven in renderState (Connect
        // free / Playit claim before claiming, Connected + address
        // after); setMode must not overwrite it back to claim.
        binding.versionLabel.text =
            if (easy) "Minecraft version" else "Minecraft version — all Leaf versions"
        val current = leafVersions.getOrNull(
            binding.versionSpinner.selectedItemPosition
        )?.id
        if (current != null) setVersionAdapter(current)
        if (::binding.isInitialized) renderState(ServerEngine.state)
        binding.consoleFrame.post {
            updateConsoleScrollbar()
            updateJumpToBottomButton()
        }
    }

    /** Newest version Leaf upstream still supports, if any. */
    private fun latestSupportedVersion(): LeafVersion? =
        leafVersions.firstOrNull { it.supported } ?: leafVersions.firstOrNull()

    /** Initial picker selection: a saved version always stays
     *  (re-entry must reuse the saved server/world, never migrate
     *  and re-download on its own); latest supported is only the
     *  fresh-install default. */
    private fun resolveInitialVersion(savedId: String): String {
        val saved = leafVersions.firstOrNull { it.id == savedId }
        if (saved != null && Prefs.hasSavedMcVersion(this))
            return saved.id
        return latestSupportedVersion()?.id ?: savedId
    }

    private fun setVersionAdapter(selected: String) {
        val latestId = latestSupportedVersion()?.id
        val labels = leafVersions.map {
            val tag = when {
                it.id == latestId -> "latest"
                it.supported -> "supported"
                // Honest without scaring: Leaf upstream no longer
                // supports it, but it still downloads and runs.
                else -> "older version"
            }
            if (easyMode) "Minecraft ${it.id}" +
                if (it.id == latestId) " (latest)" else ""
            else "Minecraft ${it.id} — Leaf, Java ${it.javaMinimum}, $tag"
        }
        suppressVersionSelection = true
        binding.versionSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, labels
        )
        val idx = leafVersions.indexOfFirst { it.id == selected }
        binding.versionSpinner.setSelection(if (idx >= 0) idx else 0)
        // Spinner callbacks fire async after layout; release the
        // suppress flag after they have had a chance to run.
        binding.versionSpinner.post { suppressVersionSelection = false }
    }

    private fun fetchLeafVersions(selected: String) {
        binding.versionStatusText.text =
            "${leafVersions.size} Leaf versions (built-in list) — checking official API…"
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val versions = LeafApi.versions()
                withContext(Dispatchers.Main) {
                    if (versions.isNotEmpty()) {
                        // Keep the saved/picked version exactly as it
                        // is; the live API list never migrates it.
                        val current = leafVersions.getOrNull(
                            binding.versionSpinner.selectedItemPosition
                        )?.id ?: selected
                        leafVersions = versions
                        val resolved = resolveInitialVersion(current)
                        setVersionAdapter(resolved)
                        val latest = latestSupportedVersion()?.id
                        binding.versionStatusText.text =
                            "${versions.size} Leaf versions loaded from official API " +
                                "(latest supported $latest, oldest ${versions.last().id})"
                        ServerEngine.log(
                            "Leaf versions: ${versions.size} from official API, " +
                                "latest supported $latest, selected $resolved")
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    binding.versionStatusText.text =
                        "${leafVersions.size} Leaf versions (built-in list; " +
                            "API check failed, will retry next open)"
                }
                ServerEngine.log("Could not fetch Leaf versions (offline?): ${e.message}")
            }
        }
    }

    private fun refreshDevice(saved: ServerConfig) {
        val info = DeviceInfo.read(this)
        device = info
        binding.deviceText.text = info.summary()
        if (!Installer.isSupportedArm()) {
            binding.deviceText.text = "⚠ Not an ARM phone — server cannot run here.\n" + info.summary()
        } else if (Installer.isArm32Only()) {
            binding.deviceText.text = "32-bit phone: ARM32 Java, heap max " +
                "1536 MB, Leaf engine only (no Pumpkin).\n" + info.summary()
        }
        // RAM slider: 1 MB steps from the minimum up to ALL free RAM
        // (max-max, e.g. 1597 MB free -> slider max 1597 MB; warn, not block).
        val maxRam = info.maxServerRamMb
        val minRam = info.minServerRamMb
        binding.ramSeek.max = (maxRam - minRam).coerceAtLeast(0)
        ramWantedMb = saved.ramMb
        ramFollowMax = false
        val wantedRam = saved.ramMb.coerceIn(minRam, maxRam)
        binding.ramSeek.progress = wantedRam - minRam
        binding.coresSeek.max = (info.cores - 1).coerceAtLeast(0)
        binding.coresSeek.progress = (saved.cores - 1).coerceIn(0, binding.coresSeek.max)
        // Chunk sliders: view/sim 2..32 chunks (progress = value-2),
        // Chunky radius 100..5000 blocks in 100-block steps.
        binding.viewDistanceSeek.progress =
            (saved.viewDistance.coerceIn(2, 32) - 2)
        binding.simulationDistanceSeek.progress =
            (saved.simulationDistance.coerceIn(2, 32) - 2)
        binding.chunkyRadiusSeek.progress =
            ((saved.chunkyRadius.coerceIn(100, 5000) - 100) / 100)
        updateRamLabel()
        updateCoresLabel()
        updateDistanceLabels()
    }

    private fun ramMb(): Int =
        (device?.minServerRamMb ?: 512) + binding.ramSeek.progress
    private fun cores(): Int = binding.coresSeek.progress + 1

    private fun updateRamLabel() {
        val info = device ?: return
        binding.ramLabel.text =
            "RAM for server: ${ramMb()} MB  (free ${info.availRamMb} MB, " +
                "system uses ${info.systemUsedMb} MB, " +
                "recommended ${info.recommendedServerRamMb} MB, " +
                "slider max ${info.maxServerRamMb} MB)"
        val warning = info.ramWarning(ramMb())
        binding.ramWarningText.text = warning ?: ""
        binding.ramWarningText.visibility =
            if (warning == null) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun updateCoresLabel() {
        val info = device ?: return
        binding.coresLabel.text = "CPU cores for server: ${cores()} of ${info.cores}" +
            if (cores() >= info.cores) "  (all cores — Android needs CPU too, may lag)" else ""
    }

    private fun viewDistance(): Int =
        (binding.viewDistanceSeek.progress + 2).coerceIn(2, 32)
    private fun simulationDistance(): Int =
        (binding.simulationDistanceSeek.progress + 2).coerceIn(2, 32)
    private fun chunkyRadius(): Int =
        (100 + binding.chunkyRadiusSeek.progress * 100).coerceIn(100, 5000)

    private fun updateDistanceLabels() {
        if (!::binding.isInitialized) return
        val view = viewDistance()
        val sim = simulationDistance()
        val radius = chunkyRadius()
        binding.viewDistanceLabel.text =
            "View / render distance: $view chunks" +
                if (view == 6) "  (phone recommended)" else ""
        binding.simulationDistanceLabel.text =
            "Simulation distance: $sim chunks" +
                if (sim == 3) "  (phone recommended)" else ""
        // Chunks in the preload circle: pi*(radius/16)^2, rough size.
        val chunks = (Math.PI * (radius / 16.0) * (radius / 16.0)).toInt()
        binding.chunkyRadiusLabel.text =
            "Chunky preload radius: $radius blocks " +
                "(~${"%,d".format(chunks)} chunks around spawn)"
        val warning = when {
            sim > view ->
                "⚠ Simulation $sim > view $view: chunks tick that nobody " +
                    "can see -- wasted CPU. Keep simulation ≤ view."
            view >= 12 || sim >= 8 ->
                "⚠ View $view / simulation $sim is heavy for a phone: " +
                    "expect lag, heat and out-of-memory kills. " +
                    "Recommended view 6, simulation 3."
            view >= 9 || sim >= 6 ->
                "⚠ View $view / simulation $sim: strong phones only, " +
                    "watch TPS/temperature in Live stats."
            else -> null
        }
        binding.distanceWarningText.text = warning ?: ""
        binding.distanceWarningText.visibility =
            if (warning == null) android.view.View.GONE
            else android.view.View.VISIBLE
    }

    /**
     * Chunky preload button. Running server: send chunky
     * world/center/radius/start to the console right away.
     * Stopped server: select Chunky (plugin on Leaf, mod on
     * Fabric/NeoForge) so it installs on next start, save the
     * radius, and tell the user to press again once Running.
     */
    private fun onChunkyClicked() {
        val radius = chunkyRadius()
        val engine = Engine.entries[binding.engineSpinner.selectedItemPosition]
        if (engine == Engine.PUMPKIN) {
            toast("Chunky needs Leaf/Fabric/NeoForge -- Pumpkin (Rust) " +
                "has no plugins/mods.")
            return
        }
        if (ServerEngine.state.phase == ServerEngine.Phase.RUNNING) {
            AlertDialog.Builder(this)
                .setTitle("Pre-generate chunks?")
                .setMessage(
                    "Chunky will generate every chunk within $radius " +
                        "blocks of spawn. On a phone this is heavy: " +
                        "keep it charging, expect heat and lag while " +
                        "it runs (progress in Console, 'chunky cancel' " +
                        "stops it). Exploring afterwards is much smoother.")
                .setPositiveButton("Start preload") { _, _ ->
                    if (ServerEngine.startChunkyPreload(this, radius))
                        toast("Chunky preload started: radius $radius blocks")
                    else
                        toast("Chunky did not start -- is it installed? " +
                            "Plugins -> Chunky, restart, try again.")
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        when (engine) {
            Engine.FABRIC, Engine.NEOFORGE -> selectedMods += "chunky"
            else -> selectedPlugins += "chunky"
        }
        // Persist selection + radius + distances without a start.
        saveConfigPreservingRam(currentConfig())
        toast("Chunky selected (radius $radius blocks). Start the " +
            "server, wait for Running, then press preload again.")
        ServerEngine.log("[PatatasMC] Chunky selected for next start, " +
            "preload radius $radius blocks.")
    }

    private fun currentConfig(): ServerConfig {
        val version = leafVersions.getOrNull(binding.versionSpinner.selectedItemPosition)
            ?: latestSupportedVersion() ?: LeafVersion("26.3", 25, true)
        if (easyMode) {
            // Kids: simple survival, everything automatic. Fresh read so
            // RAM is 75% of free RAM right now, cores all but one (8 -> 7).
            val info = DeviceInfo.read(this)
            device = info
            val savedDist = Prefs.load(this)
            return ServerConfig(
                name = binding.nameInput.text.toString().trim().ifBlank { "PatatasMC" },
                engine = Engine.LEAF,
                mcVersion = version.id,
                javaVersion = version.javaMinimum,
                ramMb = info.easyServerRamMb,
                cores = info.easyCores,
                bedrock = true,
                tunnel = true,
                cracked = false,
                whitelist = false,
                autoRestart = true,
                plugins = emptySet(),
                // Easy never resets the Advanced chunk sliders.
                viewDistance = savedDist.viewDistance,
                simulationDistance = savedDist.simulationDistance,
                chunkyRadius = savedDist.chunkyRadius,
                boostAutoTpsView = savedDist.boostAutoTpsView,
                boostEntities = savedDist.boostEntities,
                boostRedstone = savedDist.boostRedstone,
                boostHoppers = savedDist.boostHoppers,
                boostVillagers = savedDist.boostVillagers,
                boostAntiXrayOff = savedDist.boostAntiXrayOff,
                boostExplosions = savedDist.boostExplosions,
                boostAutosaveLighting = savedDist.boostAutosaveLighting,
                boostNetworkCompression = savedDist.boostNetworkCompression,
                boostFerriteCore = savedDist.boostFerriteCore,
                boostLithium = savedDist.boostLithium,
                boostKrypton = savedDist.boostKrypton,
                boostFastNoise = savedDist.boostFastNoise,
                managePlugins = false
            )
        }
        return ServerConfig(
            name = binding.nameInput.text.toString().trim().ifBlank { "PatatasMC" },
            engine = Engine.entries[binding.engineSpinner.selectedItemPosition],
            mcVersion = version.id,
            javaVersion = version.javaMinimum,
            ramMb = ramMb(),
            cores = cores(),
            bedrock = binding.bedrockSwitch.isChecked,
            tunnel = binding.tunnelSwitch.isChecked &&
                !binding.portForwardSwitch.isChecked,
            portForward = binding.portForwardSwitch.isChecked,
            cracked = binding.crackedSwitch.isChecked,
            whitelist = binding.whitelistSwitch.isChecked,
            autoRestart = binding.autoRestartSwitch.isChecked,
            plugins = selectedPlugins.toSet(),
            mods = selectedMods.toSet(),
            voiceChat = binding.voiceSwitch.isChecked,
            squaremap = binding.squaremapSwitch.isChecked,
            webDashboard = binding.dashboardSwitch.isChecked,
            autoSleepMinutes = if (binding.autoSleepSwitch.isChecked) 15 else 0,
            viewDistance = viewDistance(),
            simulationDistance = simulationDistance(),
            chunkyRadius = chunkyRadius(),
            boostAutoTpsView = binding.boostAutoTpsSwitch.isChecked,
            boostEntities = binding.boostEntitiesSwitch.isChecked,
            boostRedstone = binding.boostRedstoneSwitch.isChecked,
            boostHoppers = binding.boostHoppersSwitch.isChecked,
            boostVillagers = binding.boostVillagersSwitch.isChecked,
            boostAntiXrayOff = binding.boostAntiXrayOffSwitch.isChecked,
            boostExplosions = binding.boostExplosionsSwitch.isChecked,
            boostAutosaveLighting = binding.boostAutosaveSwitch.isChecked,
            boostNetworkCompression = binding.boostNetworkSwitch.isChecked,
            boostFerriteCore = binding.boostFerriteSwitch.isChecked,
            boostLithium = binding.boostLithiumSwitch.isChecked,
            boostKrypton = binding.boostKryptonSwitch.isChecked,
            boostFastNoise = binding.boostFastNoiseSwitch.isChecked
        )
    }

    private fun onStartClicked() {
        if (!Installer.isSupportedArm()) {
            toast("This phone is not ARM, the server cannot run here.")
            return
        }
        if (!Prefs.eulaAccepted(this)) {
            AlertDialog.Builder(this)
                .setTitle("Minecraft EULA")
                .setMessage(
                    "Running a Minecraft server means accepting the Minecraft End User " +
                        "License Agreement (minecraft.net/eula). PatatasMC downloads the " +
                        "server software from its official source; it does not include Minecraft."
                )
                .setPositiveButton("I accept") { _, _ ->
                    Prefs.setEulaAccepted(this)
                    startServer()
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        startServer()
    }

    private fun startServer() {
        refreshRamDynamic()
        val config = currentConfig()
        if (easyMode) {
            // Easy must not overwrite the user's Advanced choices
            // (plugins, RAM, switches) with its automatic values.
            val saved = Prefs.load(this)
            Prefs.save(this, saved.copy(
                name = config.name, mcVersion = config.mcVersion,
                javaVersion = config.javaVersion))
            // Service reads prefs, so hand it the real Easy config via
            // a one-shot override instead of the merged saved config.
            ServerService.pendingConfig = config
        } else {
            ServerService.pendingConfig = null
            saveConfigPreservingRam(config)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1
            )
        }
        if (!easyMode) device?.ramWarning(config.ramMb)?.let { ServerEngine.log(it) }
        HealthCheck.warnings(this).forEach { ServerEngine.log("⚠ $it") }
        requestBatteryExemption()
        ServerService.start(this)
        toast("Starting… saved files are reused; first time downloads can take a few minutes")
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun showPluginsDialog() {
        val labels = CURATED_PLUGINS.map { it.second }.toTypedArray()
        val checked = CURATED_PLUGINS.map { it.first in selectedPlugins }.toBooleanArray()
        // Edit a copy: mutating selectedPlugins live made Cancel
        // (and Back) a no-op -- the cancelled change stayed in
        // memory and the next start saved/applied it anyway.
        val pending = selectedPlugins.toMutableSet()
        AlertDialog.Builder(this)
            .setTitle("Plugins (installed on next start)")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val slug = CURATED_PLUGINS[which].first
                if (isChecked) pending += slug else pending -= slug
            }
            .setPositiveButton("Done") { _, _ ->
                selectedPlugins = pending
                Prefs.savePlugins(this, selectedPlugins)
                toast("${selectedPlugins.size} plugin(s) selected")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderState(state: ServerEngine.State) {
        val (label, color) = when {
            state.sleeping -> "💤 Sleeping — join to wake" to 0xFF7EC8FF.toInt()
            else -> when (state.phase) {
            ServerEngine.Phase.STOPPED -> "🟡 Stopped" to 0xFFFFC857.toInt()
            ServerEngine.Phase.PREPARING -> "🔵 Preparing…" to 0xFF7EC8FF.toInt()
            ServerEngine.Phase.STARTING -> "🔵 Starting…" to 0xFF7EC8FF.toInt()
            ServerEngine.Phase.RUNNING -> "🟢 Running" to 0xFF4ADE80.toInt()
            ServerEngine.Phase.STOPPING -> "🟡 Stopping…" to 0xFFFFC857.toInt()
            ServerEngine.Phase.FAILED ->
                (if (easyMode) "🔴 Something went wrong" else "🔴 Failed") to 0xFFFF6B6B.toInt()
            }
        }
        binding.statusText.text = label
        binding.statusText.setTextColor(color)
        binding.statusHintText.text = when {
            state.sleeping -> "The world is saved. Joining wakes the server."
            state.phase == ServerEngine.Phase.RUNNING ->
                "Friends can join now. Share the address below."
            state.phase == ServerEngine.Phase.PREPARING ->
                "Saved files are reused — no re-download."
            state.phase == ServerEngine.Phase.STARTING ->
                "Loading your saved world… wait for Running."
            state.phase == ServerEngine.Phase.STOPPING ->
                "Saving your world, please wait…"
            state.phase == ServerEngine.Phase.FAILED && easyMode ->
                "Your world is safe. Press Play to try again."
            state.phase == ServerEngine.Phase.FAILED ->
                state.error ?: "Check the console below for the reason."
            else -> "Press Play — your saved world loads again."
        }
        // Guided steps only help before the first start; once running
        // they just push the address/buttons down the screen.
        // Setup already done (claimed + address known): the guided
        // card only pushes Play/address down on small phones.
        val setupDone = state.playitClaimed && state.playitAddress != null
        binding.guidedCard.visibility = if (easyMode && !setupDone &&
            (state.phase == ServerEngine.Phase.STOPPED ||
                state.phase == ServerEngine.Phase.FAILED))
            android.view.View.VISIBLE else android.view.View.GONE
        binding.easyHintText.visibility = binding.guidedCard.visibility
        // Public Playit address first; LAN only as a labelled fallback.
        // (Phone bug: Running showed 10.x LAN while the real tunnel
        // lotion-strike.tun.ply.gg existed.)
        binding.addressText.text = (state.playitAddress
            ?: state.address
            ?: state.lanAddress)?.let { main ->
                // Bedrock outside has its OWN UDP tunnel address.
                state.playitBedrockAddress?.let {
                    "$main\nBedrock (phone/Windows): $it"
                } ?: main
            }
            ?: if (easyMode && state.phase == ServerEngine.Phase.FAILED)
                "Your world is safe — press Play to try again"
            else if (easyMode) null else state.error
            ?: "Your friends-join address appears here"
        // "Connected" only while the agent is actually online:
        // claimed + stored address with the agent dead (airplane
        // mode, after Stop) must not lie to kids (audit #4).
        binding.claimButton.text = when {
            state.playitClaimed && state.playitOnline ->
                if (easyMode) "🔗 Connected" else "Playit connected ✓"
            state.playitClaimed ->
                if (easyMode) "🔗 Reconnect free"
                else "Playit offline — reconnect"
            state.claimPending ->
                if (easyMode) "🔗 Finish free sign-in" else "Finish Playit claim"
            else -> if (easyMode) "🔗 Connect free" else "Playit claim"
        }
        binding.startButton.isEnabled =
            state.phase == ServerEngine.Phase.STOPPED || state.phase == ServerEngine.Phase.FAILED
        // Stop stays ENABLED while STOPPING: the second press is the
        // force-kill. Disabling it here was the 0.2.0 "Stop does
        // nothing" bug -- Stopping… forever with a dead button.
        binding.stopButton.isEnabled = state.phase == ServerEngine.Phase.RUNNING ||
            state.phase == ServerEngine.Phase.STARTING ||
            state.phase == ServerEngine.Phase.PREPARING ||
            state.phase == ServerEngine.Phase.STOPPING ||
            state.sleeping || state.claimPending || state.playitOnline
        binding.stopButton.text = when {
            state.phase == ServerEngine.Phase.STOPPING ->
                if (easyMode) "■ Force stop" else "Force stop"
            easyMode -> "■ Stop"
            else -> "Stop"
        }
        if (!easyMode && binding.portForwardSwitch.isChecked &&
            state.phase == ServerEngine.Phase.RUNNING) {
            val lan = PortForward.lanIp(this)
            if (lan != null) binding.addressText.text =
                "$lan:25565 (same Wi-Fi) · friends: your public IP " +
                    "after forwarding 25565 TCP / 19132 UDP+TCP"
        }
        // Claim link arrived after Connect free was pressed: open it
        // once, with the agent already online behind it.
        val claim = state.claimUrl
        if (openClaimWhenReady && claim != null && state.playitOnline &&
            claim != lastOpenedClaimUrl) {
            openClaimWhenReady = false
            lastOpenedClaimUrl = claim
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(claim)))
                toast("Finish the free claim in the browser — agent stays online")
            } catch (_: Exception) {
                toast("Open this link: $claim")
            }
        }
        if (state.claimPending && state.playitAddress == null) {
            binding.addressText.text = if (easyMode)
                "Almost there — finish the free sign-in in your browser"
            else
                "Playit agent online — finish the claim in your browser, then create a Minecraft Java tunnel to 127.0.0.1:25565"
        }
        // Keep Connect free tappable even before the claim link arrives,
        // so kids get an explanation instead of a dead grey button.
        binding.claimButton.isEnabled = true
    }


    /** Live RAM slider: max is always ALL currently free RAM.
     *  Only a deliberate drag to the max follows the new max
     *  (max-max stays max-max); otherwise the user's chosen value
     *  (ramWantedMb) is kept and the display merely clamps during
     *  a free-RAM dip, recovering to the choice afterwards --
     *  a clamp at the max must not turn into follow-max. Never
     *  fights the user's finger. */
    private fun refreshRamDynamic() {
        if (!::binding.isInitialized || ramSeekTouching) return
        val info = DeviceInfo.read(this)
        if (ramWantedMb <= 0) ramWantedMb =
            if (device != null) ramMb() else info.recommendedServerRamMb
        device = info
        if (!easyMode) binding.deviceText.text = info.summary()
        val minRam = info.minServerRamMb
        val maxRam = info.maxServerRamMb
        binding.ramSeek.max = (maxRam - minRam).coerceAtLeast(0)
        val wanted = if (ramFollowMax) maxRam.also { ramWantedMb = it }
            else ramWantedMb.coerceIn(minRam, maxRam)
        binding.ramSeek.progress = wanted - minRam
        updateRamLabel()
    }

    /** Save without letting a temporary free-RAM clamp overwrite
     *  the user's chosen RAM in prefs (launch still uses the
     *  clamped value from currentConfig). */
    private fun saveConfigPreservingRam(c: ServerConfig) {
        Prefs.save(this, if (!easyMode && ramWantedMb > 0 && !ramFollowMax)
            c.copy(ramMb = ramWantedMb) else c)
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) {
            refreshRamDynamic()
            updatePortForwardText()
            renderState(ServerEngine.state)
        }
    }

    /** Port-forwarding card: LAN IP, exact ports, manual steps. */
    private fun updatePortForwardText() {
        if (!::binding.isInitialized) return
        val lan = PortForward.lanIp(this)
        val gateway = PortForward.gatewayIp(this)
        val head = if (lan != null)
            "This phone (LAN IP): $lan\n" +
                "Java: $lan:${PortForward.JAVA_PORT} (TCP)\n" +
                "Bedrock: $lan:${PortForward.BEDROCK_PORT} (UDP+TCP, Geyser)\n" +
                "Router page: http://${gateway ?: "192.168.1.1"}"
        else
            "No Wi-Fi/LAN IP found. Join your home Wi-Fi -- port " +
                "forwarding does not work on mobile data."
        val publicLine = publicIpShown?.let {
            "\nYour public IP: $it" +
                if (PortForward.isPrivateOrCgnat(it))
                    " (private/CGNAT -- ISP blocks incoming, use Playit)"
                else " -- friends join $it (Java port 25565, Bedrock 19132)"
        } ?: ""
        binding.portForwardText.text = head + publicLine +
            (if (portForwardExtra.isNotBlank()) "\n\n$portForwardExtra" else "") +
            "\n\n" + PortForward.manualSteps(lan, gateway)
    }

    private fun copyLanAddress(port: Int, label: String) {
        val lan = PortForward.lanIp(this)
        if (lan == null) {
            toast("No Wi-Fi/LAN IP yet -- join your home Wi-Fi first")
            return
        }
        val address = "$lan:$port"
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("server address", address))
        toast("$label address copied: $address (same Wi-Fi; " +
            "outside friends use your public IP)")
    }

    /** UPnP open/remove, user tap only, off the UI thread. */
    private fun runUpnp(add: Boolean) {
        binding.upnpButton.isEnabled = false
        binding.upnpRemoveButton.isEnabled = false
        toast(if (add) "Asking router to open 25565 TCP + 19132 UDP+TCP (UPnP)…"
            else "Removing UPnP port mappings…")
        CoroutineScope(Dispatchers.IO).launch {
            val lines = try {
                if (add) PortForward.upnpAdd(this@MainActivity)
                else PortForward.upnpRemove(this@MainActivity)
            } catch (e: Exception) {
                listOf("UPnP failed: ${e.message}. Use the manual steps.")
            }
            lines.forEach { ServerEngine.log(it) }
            withContext(Dispatchers.Main) {
                portForwardExtra = lines.joinToString("\n")
                binding.upnpButton.isEnabled = true
                binding.upnpRemoveButton.isEnabled = true
                updatePortForwardText()
                toast(lines.firstOrNull() ?: "UPnP done")
            }
        }
    }

    /** Public IP lookup, user tap only (one IP-echo request). */
    private fun showPublicIp() {
        binding.publicIpButton.isEnabled = false
        toast("Checking public IP…")
        CoroutineScope(Dispatchers.IO).launch {
            val ip = PortForward.publicIp()
            withContext(Dispatchers.Main) {
                binding.publicIpButton.isEnabled = true
                if (ip == null) {
                    toast("Could not check public IP (offline?)")
                } else {
                    publicIpShown = ip
                    ServerEngine.log("Public IP: $ip" +
                        if (PortForward.isPrivateOrCgnat(ip))
                            " (private/CGNAT -- port forwarding from " +
                                "the internet will not work, use Playit)"
                        else " -- friends join $ip:25565 (Java) / " +
                            "$ip port 19132 (Bedrock)")
                    updatePortForwardText()
                    toast("Public IP: $ip")
                }
            }
        }
    }

    private fun copyAddress() {
        if (!easyMode && binding.portForwardSwitch.isChecked) {
            copyLanAddress(PortForward.JAVA_PORT, "Java")
            return
        }
        val state = ServerEngine.state
        // Copy the public Playit address friends join with; LAN only
        // when no tunnel address is known yet.
        val address = state.playitAddress ?: state.address ?: state.lanAddress
        if (address == null) {
            toast("No address yet — start the server first")
            return
        }
        val clean = address.substringBefore(" (").trim()
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("server address", clean))
        toast(if (state.playitAddress != null) "Public address copied: $clean"
            else "Address copied")
    }

    /** Share the friends-join address (Easy: one tap to any app). */
    private fun shareAddress() {
        val state = ServerEngine.state
        val address = state.playitAddress ?: state.address ?: state.lanAddress
        if (address == null) {
            toast("No address yet — press Play first, then share")
            return
        }
        val clean = address.substringBefore(" (").trim()
        val name = binding.nameInput.text.toString().trim()
            .ifEmpty { "PatatasMC" }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "$name Minecraft server")
            putExtra(Intent.EXTRA_TEXT,
                "Join my Minecraft server $name: $clean" +
                    (state.playitBedrockAddress?.let {
                        "\nBedrock (phone/Windows): $it"
                    } ?: ""))
        }
        try {
            startActivity(Intent.createChooser(intent, "Share server address"))
        } catch (_: Exception) {
            copyAddress()
        }
    }


    /**
     * Custom plugin search: type any name, search Modrinth, pick a result,
     * it downloads + installs automatically (build matched to the chosen
     * Minecraft version, sha512-verified) and stays selected for next starts.
     */
    private fun searchCustomPlugin() {
        val query = binding.pluginSearchInput.text.toString().trim()
        if (query.isEmpty()) {
            toast("Type a plugin name first, e.g. Chunky")
            return
        }
        toast("Searching Modrinth for \"$query\"…")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val hits = ModrinthApi.searchPlugins(query)
                withContext(Dispatchers.Main) {
                    if (hits.isEmpty()) {
                        toast("No Paper/Spigot plugin found for \"$query\"")
                        ServerEngine.log("Plugin search \"$query\": no results")
                        return@withContext
                    }
                    val labels = hits.map {
                        "${it.title} — ${it.description.take(70)} " +
                            "(${it.downloads / 1000}k downloads)"
                    }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Install which plugin?")
                        .setItems(labels) { _, which -> installCustomPlugin(hits[which]) }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast("Search failed: ${e.message}") }
                ServerEngine.log("Plugin search failed: ${e.message}")
            }
        }
    }

    private fun installCustomPlugin(hit: ModrinthApi.PluginHit) {
        val config = currentConfig()
        selectedPlugins += hit.slug
        Prefs.savePlugins(this, selectedPlugins)
        toast("Installing ${hit.title} for Minecraft ${config.mcVersion}…")
        ServerEngine.log("Plugin search: installing ${hit.title} (${hit.slug}) " +
            "for Minecraft ${config.mcVersion}")
        CoroutineScope(Dispatchers.IO).launch {
            Installer.installPlugins(
                this@MainActivity, setOf(hit.slug), config.mcVersion,
                { ServerEngine.log(it) }, cleanupDeselected = false
            )
            withContext(Dispatchers.Main) {
                toast("${hit.title} selected — installed if a ${config.mcVersion} " +
                    "build exists (see console), active on next server start")
            }
        }
    }


    private fun showModsDialog() {
        val labels = CURATED_MODS.map { it.second }.toTypedArray()
        val checked = CURATED_MODS.map { it.first in selectedMods }.toBooleanArray()
        // Edit a copy, same Cancel bug as showPluginsDialog.
        val pending = selectedMods.toMutableSet()
        AlertDialog.Builder(this)
            .setTitle("Mods (Fabric/NeoForge, installed on next start)")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val slug = CURATED_MODS[which].first
                if (isChecked) pending += slug else pending -= slug
            }
            .setPositiveButton("Done") { _, _ ->
                selectedMods = pending
                Prefs.saveMods(this, selectedMods)
                toast("${selectedMods.size} mod(s) selected")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loaderName(): String =
        if (Engine.entries[binding.engineSpinner.selectedItemPosition] == Engine.NEOFORGE)
            "neoforge" else "fabric"

    private fun searchCustomMod() {
        val query = binding.pluginSearchInput.text.toString().trim()
        if (query.isEmpty()) { toast("Type a mod name first, e.g. Lithium"); return }
        val loader = loaderName()
        toast("Searching Modrinth $loader mods for \"$query\"…")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val hits = ModrinthMods.search(query, loader, "mod")
                withContext(Dispatchers.Main) {
                    if (hits.isEmpty()) {
                        toast("No $loader mod found for \"$query\"")
                        return@withContext
                    }
                    val labels = hits.map {
                        "${it.title} — ${it.description.take(70)} " +
                            "(${it.downloads / 1000}k downloads)"
                    }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Install which mod?")
                        .setItems(labels) { _, which ->
                            val hit = hits[which]
                            selectedMods += hit.slug
                            Prefs.saveMods(this@MainActivity, selectedMods)
                            val config = currentConfig()
                            toast("Installing ${hit.title}…")
                            CoroutineScope(Dispatchers.IO).launch {
                                Installer.installMods(this@MainActivity,
                                    setOf(hit.slug), config.mcVersion, loader,
                                    { ServerEngine.log(it) }, cleanupDeselected = false)
                                withContext(Dispatchers.Main) {
                                    toast("${hit.title} installed if a build exists " +
                                        "(see console), active on next start")
                                }
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast("Search failed: ${e.message}") }
            }
        }
    }

    private fun searchModpack() {
        val query = binding.pluginSearchInput.text.toString().trim()
        if (query.isEmpty()) {
            toast("Type a modpack name in the search box first")
            return
        }
        val loader = loaderName()
        toast("Searching Modrinth $loader modpacks for \"$query\"…")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val hits = ModrinthMods.search(query, loader, "modpack")
                withContext(Dispatchers.Main) {
                    if (hits.isEmpty()) {
                        toast("No $loader modpack found for \"$query\"")
                        return@withContext
                    }
                    val labels = hits.map {
                        "${it.title} — ${it.description.take(70)} " +
                            "(${it.downloads / 1000}k downloads)"
                    }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Install which modpack? (stop server first)")
                        .setItems(labels) { _, which ->
                            if (ServerEngine.isRunning) {
                                toast("Stop the server first, then install the modpack")
                                return@setItems
                            }
                            val hit = hits[which]
                            val config = currentConfig()
                            toast("Installing modpack ${hit.title}… see console")
                            CoroutineScope(Dispatchers.IO).launch {
                                try {
                                    Installer.installModpack(this@MainActivity,
                                        hit.slug, config.mcVersion, loader) {
                                        ServerEngine.log(it)
                                    }
                                    withContext(Dispatchers.Main) {
                                        toast("Modpack ${hit.title} installed — press Start")
                                    }
                                } catch (e: Exception) {
                                    ServerEngine.log("Modpack failed: ${e.message}")
                                    withContext(Dispatchers.Main) {
                                        toast("Modpack failed: ${e.message}")
                                    }
                                }
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast("Search failed: ${e.message}") }
            }
        }
    }

    /** Local web dashboard link (same Wi-Fi, token-protected). */
    private fun openDashboard() {
        if (!binding.dashboardSwitch.isChecked) {
            toast("Turn on Web dashboard first, then start the server")
            return
        }
        val ip = ServerEngine.lanAddress() ?: run {
            toast("No Wi-Fi address yet — connect to Wi-Fi")
            return
        }
        val url = "http://$ip:${WebDashboard.PORT}/?token=${Prefs.dashboardToken(this)}"
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("dashboard", url))
        toast("Dashboard link copied: $url")
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (_: Exception) {}
    }

    /** Share a backup zip to Drive / Files / anywhere (cloud backup). */
    private fun shareBackup(file: File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "gr.patatasmc.app.files", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "PatatasMC world backup ${file.name}")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Save backup to Drive / share"))
        } catch (e: Exception) {
            toast("Share failed: ${e.message}")
        }
    }

    /**
     * Videogame-style save slots. Easy ([simple]): save current world
     * or load a save, nothing else. Advanced: full manager with
     * rename/delete. Create/load only while stopped; loading backs
     * up the current world first and rolls back on failure
     * (SaveSlots.load). Delete/rename always confirm first and only
     * ever touch the slot's own folder.
     */
    private fun showSaveSlotsDialog(simple: Boolean) {
        if (serverBusyForWorldChange()) {
            toast("Stop the server first, then use save slots")
            return
        }
        if (importInProgress) {
            toast("A world operation is already running…")
            return
        }
        val slots = SaveSlots.list(this)
        val labels = (listOf("➕ Save current world") +
            slots.map { it.label() }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(if (simple) "🎮 Saves" else "🎮 Save slots")
            .setMessage(
                if (slots.isEmpty())
                    "No saves yet. Save the current world, play, " +
                        "and load this save any time to come back."
                else "Tap a save to load it. Loading backs up the " +
                    "current world first.")
            .setItems(labels) { _, which ->
                if (which == 0) promptCreateSlot(simple)
                else {
                    val slot = slots[which - 1]
                    if (simple) confirmLoadSlot(slot, simple)
                    else showSlotActions(slot)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun promptCreateSlot(simple: Boolean) {
        val input = EditText(this).apply {
            hint = "Save name"
            setText("Save " + java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm", java.util.Locale.US)
                .format(java.util.Date()))
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("➕ Save current world")
            .setMessage("Snapshot of the world, playerdata and " +
                "server config, saved on this phone.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                if (serverBusyForWorldChange()) {
                    toast("Stop the server first, then save")
                    return@setPositiveButton
                }
                if (importInProgress) {
                    toast("A world operation is already running…")
                    return@setPositiveButton
                }
                // Capture UI state on the main thread: currentConfig()
                // reads spinners/switches/nameInput and input is a View;
                // touching either from Dispatchers.IO risks a crash or
                // an inconsistent snapshot config in the save slot.
                val slotName = input.text.toString().trim()
                val config = currentConfig()
                importInProgress = true
                toast("Saving world…")
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val slot = SaveSlots.create(
                            this@MainActivity,
                            slotName,
                            config) { ServerEngine.log(it) }
                        withContext(Dispatchers.Main) {
                            toast("Saved: ${slot.name}")
                        }
                    } catch (e: Exception) {
                        ServerEngine.log("Save slot failed: ${e.message}")
                        withContext(Dispatchers.Main) {
                            toast("Save failed: ${e.message}")
                        }
                    } finally {
                        importInProgress = false
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSlotActions(slot: SaveSlots.Slot) {
        AlertDialog.Builder(this)
            .setTitle(slot.label())
            .setItems(arrayOf(
                "▶ Load this save",
                "✏ Rename",
                "🗑 Delete")) { _, action ->
                when (action) {
                    0 -> confirmLoadSlot(slot, simple = false)
                    1 -> promptRenameSlot(slot)
                    2 -> AlertDialog.Builder(this)
                        .setTitle("Delete '${slot.name}'?")
                        .setMessage("Only this save slot is deleted. " +
                            "Your current world is not touched.")
                        .setPositiveButton("Delete") { _, _ ->
                            // Re-check at confirm time (dialog chain
                            // takes time; auto-wake/another world op
                            // may have started) and delete off the UI
                            // thread: deleteRecursively on a GB slot
                            // froze the app (ANR) when run inline.
                            if (serverBusyForWorldChange()) {
                                toast("Stop the server first, then delete")
                                return@setPositiveButton
                            }
                            if (importInProgress) {
                                toast("A world operation is already running…")
                                return@setPositiveButton
                            }
                            importInProgress = true
                            toast("Deleting save…")
                            CoroutineScope(Dispatchers.IO).launch {
                                try {
                                    SaveSlots.delete(this@MainActivity, slot)
                                    ServerEngine.log(
                                        "[PatatasMC] Save slot deleted: '${slot.name}'")
                                    withContext(Dispatchers.Main) {
                                        toast("Save deleted")
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        toast("Delete failed: ${e.message}")
                                    }
                                } finally {
                                    importInProgress = false
                                }
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptRenameSlot(slot: SaveSlots.Slot) {
        val input = EditText(this).apply {
            setText(slot.name)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("✏ Rename save")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                if (importInProgress) {
                    toast("A world operation is already running…")
                    return@setPositiveButton
                }
                try {
                    SaveSlots.rename(
                        this, slot, input.text.toString().trim())
                    toast("Renamed")
                } catch (e: Exception) {
                    toast("Rename failed: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmLoadSlot(slot: SaveSlots.Slot, simple: Boolean) {
        AlertDialog.Builder(this)
            .setTitle("▶ Load '${slot.name}'?")
            .setMessage("The current world is backed up first " +
                "(backups/before-load-slot-…zip), then this save " +
                "becomes the live world. Nothing is lost.")
            .setPositiveButton("Load save") { _, _ ->
                if (serverBusyForWorldChange()) {
                    toast("Stop the server first, then load")
                    return@setPositiveButton
                }
                if (importInProgress) {
                    toast("A world operation is already running…")
                    return@setPositiveButton
                }
                importInProgress = true
                toast("Loading save… current world backed up first")
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        SaveSlots.load(this@MainActivity, slot) {
                            ServerEngine.log(it)
                        }
                        withContext(Dispatchers.Main) {
                            toast("Save loaded: ${slot.name}. Press Play.")
                        }
                    } catch (e: Exception) {
                        ServerEngine.log("Load save failed: ${e.message}")
                        withContext(Dispatchers.Main) {
                            toast("Load failed: ${e.message}")
                        }
                    } finally {
                        importInProgress = false
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showBackupsDialog() {
        val backups = BackupManager.listBackups(this)
        val labels = (listOf(
            "➕ Backup world now",
            "🌍 Import world / map zip…",
            "📁 Import world / map folder…") +
            backups.map { "↩ Restore ${it.name} (${it.length() / (1024 * 1024)} MB)" })
            .toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("World backups — restore or save to Drive")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> {
                        // Same guard as restore/load/import: zipping the
                        // world while the server is saving it (or while
                        // another world operation swaps folders) gives
                        // an inconsistent snapshot that still verifies
                        // as a valid zip. Two taps also raced the same
                        // .part name. Stop first, one operation at a time.
                        if (serverBusyForWorldChange()) {
                            toast("Stop the server first, then back up")
                            return@setItems
                        }
                        if (importInProgress) {
                            toast("A world operation is already running…")
                            return@setItems
                        }
                        importInProgress = true
                        toast("Backing up world…")
                        CoroutineScope(Dispatchers.IO).launch {
                            try {
                                BackupManager.backupWorld(this@MainActivity) { ServerEngine.log(it) }
                                withContext(Dispatchers.Main) { toast("Backup saved") }
                            } catch (e: Exception) {
                                ServerEngine.log("Backup failed: ${e.message}")
                                withContext(Dispatchers.Main) {
                                    toast("Backup failed: ${e.message}")
                                }
                            } finally {
                                importInProgress = false
                            }
                        }
                    }
                    1 -> launchImportZip()
                    2 -> launchImportFolder()
                    else -> {
                        val picked = backups[which - 3]
                        AlertDialog.Builder(this)
                            .setTitle(picked.name)
                            .setItems(arrayOf(
                                "↩ Restore this backup",
                                "☁ Share / save to Drive")) { _, action ->
                                if (action == 1) shareBackup(picked)
                                else restorePicked(picked)
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** True while swapping the world folder would fight a live server. */
    private fun serverBusyForWorldChange(): Boolean =
        ServerEngine.isRunning || ServerEngine.state.sleeping ||
            ServerEngine.state.claimPending ||
            ServerEngine.state.phase in listOf(
            ServerEngine.Phase.PREPARING, ServerEngine.Phase.STARTING,
            ServerEngine.Phase.RUNNING, ServerEngine.Phase.STOPPING)

    /**
     * Advanced: import the user's own saved world / adventure map.
     * Zip file or whole folder, picked with Android's file picker (SAF).
     * The world is staged + level.dat-validated first and the current
     * world backed up before anything is replaced (WorldImporter).
     */
    private fun showImportWorldDialog() {
        if (serverBusyForWorldChange()) {
            toast("Stop the server first, then import a world")
            return
        }
        if (importInProgress) {
            toast("An import is already running…")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("🌍 Import world / map")
            .setMessage(
                "Pick your saved world or adventure map from this phone. " +
                    "Region, datapacks and playerdata are kept. " +
                    "Your current world is backed up first.")
            .setItems(arrayOf(
                "🗜 Zip file (.zip world / map)",
                "📁 Folder (world / map folder)")) { _, which ->
                if (which == 0) launchImportZip() else launchImportFolder()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchImportZip() {
        if (serverBusyForWorldChange()) {
            toast("Stop the server first, then import a world")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Some file managers label map zips octet-stream; accept the
            // zip family and let level.dat validation judge the content.
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/zip", "application/x-zip-compressed",
                "application/octet-stream"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_IMPORT_WORLD_ZIP)
    }

    private fun launchImportFolder() {
        if (serverBusyForWorldChange()) {
            toast("Stop the server first, then import a world")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_IMPORT_WORLD_FOLDER)
    }

    private fun restorePicked(file: File) {
        if (serverBusyForWorldChange()) {
            toast("Stop the server first, then restore")
            return
        }
        if (importInProgress) {
            toast("An import is already running…")
            return
        }
        importInProgress = true
        toast("Restoring ${file.name}… current world is backed up first")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                BackupManager.restoreWorld(this@MainActivity, file) {
                    ServerEngine.log(it)
                }
                withContext(Dispatchers.Main) { toast("World restored") }
            } catch (e: Exception) {
                ServerEngine.log("Restore failed: ${e.message}")
                withContext(Dispatchers.Main) { toast("Restore failed: ${e.message}") }
            } finally {
                importInProgress = false
            }
        }
    }

    @Deprecated("SAF result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_IMPORT_WORLD_ZIP &&
            requestCode != REQUEST_IMPORT_WORLD_FOLDER) return
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (serverBusyForWorldChange()) {
            toast("Stop the server first, then import")
            return
        }
        if (importInProgress) {
            toast("An import is already running…")
            return
        }
        importInProgress = true
        toast("Reading world… checking level.dat")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prepared = if (requestCode == REQUEST_IMPORT_WORLD_ZIP)
                    WorldImporter.prepareFromZip(this@MainActivity, uri) {
                        ServerEngine.log(it)
                    }
                else
                    WorldImporter.prepareFromTree(this@MainActivity, uri) {
                        ServerEngine.log(it)
                    }
                withContext(Dispatchers.Main) { confirmImport(prepared) }
            } catch (e: Exception) {
                ServerEngine.log("Import failed: ${e.message}")
                withContext(Dispatchers.Main) {
                    importInProgress = false
                    toast("Import failed: ${e.message}")
                }
            }
        }
    }

    /** Show what was found; install only on explicit confirmation. */
    private fun confirmImport(prepared: WorldImporter.PreparedImport) {
        AlertDialog.Builder(this)
            .setTitle("Import this world?")
            .setMessage(prepared.info.summary(prepared.sourceLabel))
            .setPositiveButton("Import world") { _, _ ->
                if (serverBusyForWorldChange()) {
                    WorldImporter.discard(prepared)
                    importInProgress = false
                    toast("Stop the server first, then import")
                    return@setPositiveButton
                }
                toast("Importing… current world is backed up first")
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val backup = WorldImporter.install(
                            this@MainActivity, prepared, "before-import") {
                            ServerEngine.log(it)
                        }
                        withContext(Dispatchers.Main) {
                            toast("World imported" +
                                (backup?.let { " (old world: ${it.name})" } ?: ""))
                        }
                    } catch (e: Exception) {
                        WorldImporter.discard(prepared)
                        ServerEngine.log("Import failed: ${e.message}")
                        withContext(Dispatchers.Main) {
                            toast("Import failed: ${e.message}")
                        }
                    } finally {
                        importInProgress = false
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                WorldImporter.discard(prepared)
                importInProgress = false
                toast("Import cancelled — current world untouched")
            }
            .setOnCancelListener {
                WorldImporter.discard(prepared)
                importInProgress = false
            }
            .show()
    }

    private fun showFilesDialog(dir: File) {
        val entries = dir.listFiles()?.sortedWith(
            compareByDescending<File> { it.isDirectory }.thenBy { it.name }
        ) ?: emptyList()
        val labels = entries.map {
            if (it.isDirectory) "📁 ${it.name}/" else "📄 ${it.name} (${it.length() / 1024} KB)"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(dir.name.ifBlank { "server" })
            .setItems(labels) { _, which ->
                val file = entries[which]
                when {
                    file.isDirectory -> showFilesDialog(file)
                    file.extension in listOf("properties", "yml", "yaml", "json", "txt", "toml") &&
                        file.length() < 200_000 -> showTextFileDialog(file)
                    else -> toast("${file.name}: ${file.length() / 1024} KB")
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTextFileDialog(file: File) {
        val editor = EditText(this).apply {
            setText(file.readText())
            textSize = 12f
            setPadding(32, 24, 32, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setView(editor)
            .setPositiveButton("Save") { _, _ ->
                // Atomic: a kill mid-save must not truncate a config
                // (that crashes the next start inside Configurate).
                AtomicFiles.writeText(file, editor.text.toString())
                val issue = if (file.extension in listOf("yml", "yaml"))
                    YamlGuard.validate(file) else null
                toast(if (issue == null)
                    "Saved ${file.name} (restart server to apply)"
                else "Saved, but YAML looks broken: $issue. " +
                    "On Start it will be backed up and regenerated.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPlayersDialog() {
        val input = EditText(this).apply {
            hint = "Player name"
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Players")
            .setMessage("Add a friend to the whitelist, or make them " +
                "operator (OP). Server must be running.\n\n" +
                "Bedrock (phone/Windows) names start with a dot in " +
                "the whitelist — type e.g. .Steve for Bedrock Steve.")
            .setView(input)
            .setPositiveButton("Whitelist add") { _, _ ->
                playerNameOrToast(input.text.toString())?.let {
                    runServerCommand("whitelist add $it")
                }
            }
            .setNeutralButton("Make OP") { _, _ ->
                playerNameOrToast(input.text.toString())?.let {
                    runServerCommand("op $it")
                }
            }
            .setNegativeButton("Check updates") { _, _ ->
                val config = currentConfig()
                CoroutineScope(Dispatchers.IO).launch {
                    UpdateChecker.check(this@MainActivity, config) { ServerEngine.log(it) }
                }
            }
            .show()
    }

    /** One player name only: letters/digits/underscore, optional
     *  leading dot for Bedrock/Floodgate names. Anything else
     *  (spaces, slashes) could smuggle extra console arguments. */
    private fun playerNameOrToast(raw: String): String? {
        val name = raw.trim()
        if (!name.matches(Regex("\\.?[A-Za-z0-9_]{1,16}"))) {
            toast("Type one player name (Bedrock: .Name)")
            return null
        }
        return name
    }

    private fun runServerCommand(command: String) {
        try {
            ServerEngine.sendCommand(command)
            toast("Sent: $command")
        } catch (e: Exception) {
            toast("Start the server first")
        }
    }

    companion object {
        private const val REQUEST_IMPORT_WORLD_ZIP = 42
        private const val REQUEST_IMPORT_WORLD_FOLDER = 43
    }


    /**
     * Feedback/problem report by email intent: no account, no backend,
     * nothing is sent automatically. The user writes the message, chooses
     * whether device/app info is included, and sends it from their own
     * mail app to the developer.
     */
    private fun showFeedbackDialog() {
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val message = EditText(this).apply {
            hint = "Idea, problem, or what broke?"
            minLines = 3
        }
        val includeInfo = CheckBox(this).apply {
            text = "Include app version + phone model (helps fix bugs)"
            isChecked = true
        }
        container.addView(message)
        container.addView(includeInfo)
        AlertDialog.Builder(this)
            .setTitle("Feedback / problem")
            .setMessage("Opens your email app. Nothing is sent until you press send there.")
            .setView(container)
            .setPositiveButton("Open email") { _, _ ->
                val body = buildString {
                    append(message.text.toString().trim())
                    if (includeInfo.isChecked) {
                        val info = DeviceInfo.read(this@MainActivity)
                        val version = try {
                            packageManager.getPackageInfo(packageName, 0).versionName
                        } catch (_: Exception) { "?" }
                        append("\n\n---\nPatatasMC $version")
                        append("\nPhone: ${Build.MANUFACTURER} ${Build.MODEL} (${info.abi})")
                        append("\nAndroid: ${info.androidRelease}")
                        append("\n${info.ramTotalText()}, cores: ${info.cores}")
                        append("\nServer state: ${ServerEngine.state.phase}")
                    }
                }
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("mailto:manassisbantinos@gmail.com")
                    putExtra(Intent.EXTRA_SUBJECT, "PatatasMC feedback")
                    putExtra(Intent.EXTRA_TEXT, body)
                }
                try {
                    startActivity(intent)
                } catch (_: Exception) {
                    toast("No email app found. Write to manassisbantinos@gmail.com")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
