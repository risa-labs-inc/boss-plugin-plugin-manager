package ai.rever.boss.plugin.dynamic.pluginmanager

import ai.rever.boss.plugin.api.ApplicationEventBus
import ai.rever.boss.plugin.api.CustomPluginEvent
import ai.rever.boss.plugin.api.InaccessiblePluginInfo
import ai.rever.boss.plugin.api.McpServerController
import ai.rever.boss.plugin.api.SupabaseDataProvider
import ai.rever.boss.plugin.logging.BossLogger
import ai.rever.boss.plugin.logging.LogCategory
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.OrgAccess
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.canPublishAnywhereWith
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.orgPublishTargets
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.PluginPageUrl
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.parseHandoffToken
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.OrganisationPlugin
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.PanelLaunchRoute
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.RegisteredSurface
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.panelHostTabInfo
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.panelLaunchRoute
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.resolveLaunchSurface
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.supportsOpenPanelAsTab
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.orgAccessRoute
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.Membership
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.PublishTarget
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.parsePublishTargets
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.parseMembership
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.parseHandoffToken
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.parsePendingRequest
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.retainPendingRequest
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.submitRequestError
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.rever.boss.plugin.api.McpToolRegistry
import ai.rever.boss.plugin.api.NewTabContext
import ai.rever.boss.plugin.api.PanelEventProvider
import ai.rever.boss.plugin.api.PanelId
import ai.rever.boss.plugin.api.PanelRegistry
import ai.rever.boss.plugin.api.RoleManagementProvider
import ai.rever.boss.plugin.api.SplitViewOperations
import ai.rever.boss.plugin.api.TabRegistry
import ai.rever.boss.plugin.dynamic.pluginmanager.api.*
import ai.rever.boss.plugin.dynamic.pluginmanager.realtime.StoreChangeEvent
import ai.rever.boss.plugin.dynamic.pluginmanager.realtime.shouldPoll
import ai.rever.boss.plugin.dynamic.pluginmanager.realtime.shouldResync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Tab types for the Plugin Manager panel.
 * Matching bundled plugin-panel-manager exactly.
 */
enum class PluginManagerTab {
    INSTALLED,
    AVAILABLE,
    UPDATES,
    MCP,
    PUBLISH
}

/**
 * State for the Plugin Manager panel.
 * Matching bundled plugin-panel-manager exactly.
 */
data class PluginManagerState(
    val currentTab: PluginManagerTab = PluginManagerTab.INSTALLED,
    val installedPlugins: List<InstalledPluginState> = emptyList(),
    val availablePlugins: List<PluginStoreItem> = emptyList(),
    val updates: List<UpdateInfo> = emptyList(),
    /**
     * Newer versions this host cannot load, so the Updates tab can say so.
     *
     * Kept beside [updates] rather than mixed into them: they are not actionable, and putting them
     * in the same list would give "Update All" something it cannot do.
     */
    val blockedUpdates: List<BlockedUpdateNotice> = emptyList(),
    val isLoading: Boolean = false,
    /** Per-plugin loading state — tracks which plugins are currently being installed/updated/uninstalled. */
    val busyPlugins: Set<String> = emptySet(),
    /**
     * Plugins the HOST reports a transfer for, whoever started it.
     *
     * [busyPlugins] only knows what this panel did, so an update started from the
     * update toast, from another window's Toolbox, or from the host's own
     * "Update Available" prompt left this panel's button looking idle - and
     * pressing it then raced the install already running.
     */
    val transferringPlugins: Set<String> = emptySet(),
    val searchQuery: String = "",
    /**
     * Organisation slug to narrow every tab to, or null for all of them.
     *
     * A slug rather than an id: it is what the badge shows and what the chip is labelled with, so
     * comparing against the same string the user is reading leaves nothing to translate. The
     * catalogue is the only source of both.
     */
    val orgFilter: String? = null,
    /**
     * Organisations the signed-in user may publish a plugin for.
     *
     * From the server's own `can_publish`, so an entry here is one the publish endpoint will
     * accept. Empty offers no picker and lets the server derive the organisation as before.
     */
    val publishTargets: List<PublishTarget> = emptyList(),
    val error: String? = null,
    val isStoreAdmin: Boolean = false,
    /**
     * Whether the user holds the GLOBAL publishing right (store admin OR `plugins.create`).
     *
     * Distinct from [canPublish]: this one reaches the BOSS store, and it is the only thing that
     * does. An org-scoped publisher may publish for their own organisations and nowhere else.
     */
    val canPublishGlobally: Boolean = false,
    /** Installed plugins hidden from this (non-admin) user for lack of permissions. */
    val inaccessiblePlugins: List<InaccessiblePluginInfo> = emptyList(),
    val realtimeConnected: Boolean = false,
    /** Open version-history / downgrade sheet, or null when closed. */
    val versionSheet: VersionSheetState? = null,
    /** Prompt shown after an update to reset running instances / restart BOSS, or null. */
    val postUpdatePrompt: PostUpdatePrompt? = null,
    /**
     * RBAC permission glossary: name → description, fetched best-effort from
     * RoleManagementProvider (empty when unavailable, e.g. non-admin users).
     * Used by the MCP dialog to explain what each required permission grants.
     */
    val permissionDescriptions: Map<String, String> = emptyMap(),
    /**
     * The signed-in user's organisation membership.
     *
     * NULL while the lookup is in flight, or when there is no Supabase provider to ask -- the
     * two are told apart by `organisationServiceAvailable`. Null renders the section's "checking"
     * state, never an assertion about what they belong to: see [orgRequestState]. A Boolean
     * defaulting to false would tell every existing member they are in no organisation for the
     * length of a round trip.
     */
    val membership: Membership? = null,
    /**
     * Whether an organisation-creation request is awaiting review.
     *
     * A SEPARATE read from membership: submit_organisation_request writes to
     * organisation_requests and creates no membership row, so refreshing membership alone could
     * never move the request control off "Request an organisation".
     */
    val hasPendingOrgRequest: Boolean = false,
    /**
     * Whether an organisation read has completed at least once, whatever it said.
     *
     * Separates "still waiting" from "asked and learned nothing": both leave [membership] null,
     * and only the first is worth showing a spinner for. Without it a failed read renders
     * "Checking your organisations..." with a disabled button forever - see [orgRequestState].
     */
    val organisationReadCompleted: Boolean = false,
    /** True while the "request an organisation" dialog is open. */
    val organisationRequestOpen: Boolean = false,
    /** True while a request is in flight, so the dialog can disable its submit. */
    val organisationRequestBusy: Boolean = false,
    /** Server-side refusal to show inside the dialog, or null. */
    val organisationRequestError: String? = null,
    /**
     * Installed plugins that have a panel or tab [openPlugin] can actually open.
     *
     * A set rather than a per-plugin flag so both the Installed and Store lists can ask the
     * same question with one membership check, and so a plugin registering or unregistering
     * its panel moves the button in both places at once.
     */
    val openablePlugins: Set<String> = emptySet(),
    /** True while an update check is in flight, for the Updates-tab refresh affordance. */
    val isCheckingUpdates: Boolean = false,
    /**
     * The last failed check as a user-facing string, cleared when a new check starts.
     * Lets the Updates tab tell "couldn't check" apart from "up to date", which an empty [updates] list cannot.
     */
    val updatesError: String? = null,
    /** Epoch millis of the last SUCCESSFUL update check, or null if none has completed yet. */
    val updatesLastChecked: Long? = null
) {
    /**
     * Every plugin whose buttons should read as busy: what this panel started,
     * plus what the host reports anyone else is transferring.
     *
     * One property rather than a union at each call site - there are five of them,
     * and the one that was missed is exactly how a button comes to offer Install
     * for something already installing.
     *
     * `by lazy`, not a `get()`: five call sites read it per recomposition, and a getter
     * allocated a fresh set for each. One per state instance instead, which is what a
     * data class recreated on every change wants. Not part of equals, which is correct -
     * it is derived from two fields that are.
     */
    val activePlugins: Set<String> by lazy { busyPlugins + transferringPlugins }

    /**
     * The organisations to offer in the publish picker.
     *
     * Everything the server said they may publish for when they hold the global right - "publish
     * this to the BOSS store" is a legitimate choice for a `boss_plugin_admin`. Non-system only
     * otherwise, because that is the only thing the server will accept from them.
     */
    val offeredPublishTargets: List<PublishTarget>
        get() = if (canPublishGlobally) publishTargets else orgPublishTargets(publishTargets)

    /**
     * Whether the publishing surfaces are reachable at all: the global right, or an organisation
     * that admits them.
     *
     * DERIVED, not stored, and that is the point: [canPublishGlobally] is written by `refresh` and
     * [publishTargets] by `refreshOrganisationMembership`, two independent coroutines with no
     * ordering between them. A stored flag computed by whichever finished first would be wrong for
     * whatever the other one carried, and the failure is invisible - a Create tab that is simply
     * missing until the next refresh happens to interleave the other way.
     */
    val canPublish: Boolean get() = canPublishAnywhereWith(canPublishGlobally, publishTargets)
}

/**
 * Prompt shown after a successful update so the new version actually takes effect.
 * Offers to reset the plugin's running instances (close their tabs), to hot-swap the
 * API layer (API plugin update — reloads every plugin), or — for updates only a full
 * restart can apply — to restart BOSS.
 */
data class PostUpdatePrompt(
    /** Plugins the confirm action applies to. */
    val pluginIds: List<String>,
    /** "<name>" for a single plugin, or "N plugins" for update-all. */
    val displayName: String,
    /** Which apply action to offer. */
    val kind: Kind,
    /** Total open instances that would be reset (only meaningful for [Kind.RESET]). */
    val instanceCount: Int = 0,
    /** On-disk JAR of the updated API plugin (only set for [Kind.API_SWAP]). */
    val apiJarPath: String? = null
) {
    enum class Kind { RESTART, RESET, API_SWAP }
}

/**
 * State for the per-plugin version-history sheet (Update / Downgrade + IPC
 * compatibility badges).
 */
data class VersionSheetState(
    val pluginId: String,
    val displayName: String,
    /**
     * NULL when the plugin is not installed (the sheet is reachable from the store too).
     *
     * Nullable rather than a blank sentinel: `InstalledPluginState.version` is non-null but may
     * be empty, so "" would make an installed plugin with no version string read as not
     * installed - and offer Install on every row.
     */
    val installedVersion: String?,
    val isLoading: Boolean = true,
    val versions: List<PluginVersionInfo> = emptyList(),
    val hostIpcVersion: String? = IpcCompat.hostVersion,
    val error: String? = null
)

/**
 * ViewModel for the Plugin Manager panel.
 * Matching bundled plugin-panel-manager exactly.
 *
 * Uses the shared [PluginManagerCore] instances (API impl + realtime client);
 * the core owns their lifecycle, so panel close only cancels this ViewModel's
 * own collectors.
 */
@OptIn(FlowPreview::class)
class PluginManagerViewModel(
    parentScope: CoroutineScope,
    core: PluginManagerCore,
    private val onOpenUrl: ((String) -> Unit)? = null,
    /** Registry of plugin-contributed MCP tools, for the MCP tab. Null if unavailable. */
    val mcpToolRegistry: McpToolRegistry? = null,
    /**
     * Lazy resolver for the MCP server control surface (terminal-tab's plugin
     * API). Resolved per-render, NOT at construction: plugin-manager loads
     * before terminal-tab (loadPriority 5 vs 10), so getPluginAPI is null until
     * terminal-tab registers.
     */
    val mcpServerControllerProvider: () -> McpServerController? = { null },
    /** Role management provider for the permission-description glossary; null for non-admins. */
    private val roleManagementProvider: RoleManagementProvider? = null,
    /** Reveals a sidebar panel by id (host >= 9.2.33); used to launch Tool Creator from the Create tab. */
    private val panelEventProvider: PanelEventProvider? = null,
    /** Event bus for signaling Tool Creator to open its New Tool dialog. */
    private val applicationEventBus: ApplicationEventBus? = null,
    /** This window's id, needed to target panel-open events. */
    private val windowId: String? = null,
    /**
     * Registered panels, used to resolve "open this plugin" to a real panel id. The Toolbox
     * cannot guess one: a panel id is the plugin's own choice and is not derivable from the
     * plugin id, so the registry is the only source.
     */
    private val panelRegistry: PanelRegistry? = null,
    /** Registered tab types, for plugins that contribute a tab rather than a panel. */
    private val tabRegistry: TabRegistry? = null,
    /** Opens a tab in the main area, for the tab-type branch of [openPlugin]. */
    private val splitViewOperations: SplitViewOperations? = null,
    /**
     * Read-only Supabase access, for the two questions the Toolbox asks about organisations: does
     * this user belong to any, and do they have a request in the queue. Null when Supabase is
     * unavailable, which is reported as [organisationServiceAvailable] rather than left to look
     * like a read that has not come back yet.
     */
    private val supabaseDataProvider: SupabaseDataProvider? = null
) {
    /**
     * Whether organisation reads and the request submission can happen at all in this host.
     *
     * Constant for the life of the ViewModel, so it is a plain val rather than a state field: a
     * default in the state class would be a lie for one frame in whichever direction it defaulted.
     * Without it, "no provider" and "the read has not answered yet" are the same nullable
     * membership, and the second resolves while the first never does - so the section would say
     * "Checking your organisations..." forever.
     */
    val organisationServiceAvailable: Boolean = supabaseDataProvider != null

    private val logger = BossLogger.forComponent("PluginManager")

    /**
     * Which organisation read is the current one.
     *
     * `_state.update` stops a stale snapshot clobbering a field; it does NOT stop an older
     * RESPONSE landing after a newer one and writing what it read. Three call sites can have
     * reads in flight at once (`refresh`, the header button, the tail of
     * `submitOrganisationRequest`), and the damaging order is reachable: a manual refresh whose
     * empty request-queue answer lands AFTER a submission would clear the optimistic
     * `hasPendingOrgRequest` and re-offer the button, which is the duplicate submission that
     * PENDING exists to prevent.
     *
     * Atomic because the three call sites are not on one thread.
     */
    private val organisationReadGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    // Child scope of the plugin scope: cancelled in dispose() so collectors of a
    // closed panel don't leak, while plugin unload still cancels everything.
    private val scope = CoroutineScope(
        parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job])
    )

    private val apiImpl = core.apiImpl
    private val api: PluginManagerAPI = core.api
    private val loaderDelegate = core.loaderDelegate
    private val transferReporter = core.reporter

    private val _state = MutableStateFlow(PluginManagerState())
    val state: StateFlow<PluginManagerState> = _state.asStateFlow()
    private val updateChecker = UpdateChecker(
        state = _state,
        fetch = { apiImpl.checkForUpdatesResult() },
        reportFailure = { logger.warn(LogCategory.NETWORK, "Update check failed", error = it) },
    )

    /** Held in a field so [dispose] can detach it — the registries outlive this panel. */
    private val registryListener: () -> Unit = { recomputeOpenablePlugins() }

    init {
        // Observe installed plugins from API and convert to InstalledPluginState
        scope.launch {
            api.observeInstalledPlugins().collect { plugins ->
                val installedStates = plugins.map { plugin ->
                    InstalledPluginState(
                        pluginId = plugin.pluginId,
                        displayName = plugin.displayName,
                        version = plugin.version,
                        description = plugin.description,
                        enabled = plugin.isEnabled,
                        healthy = true, // LoadedPluginInfo.healthy comes from PluginState.LOADED check
                        canUnload = plugin.canUnload,
                        jarPath = plugin.jarPath,
                        url = plugin.url.ifEmpty { null },
                        requiresAdmin = false,
                        isIncompatible = plugin.isIncompatible
                    )
                }
                // update, NOT `_state.value = _state.value.copy(...)`: this races
                // refreshOrganisationMembership, and a plain read-modify-write here reset
                // `membership` to null from a stale snapshot - which took the whole organisation
                // section, and formerly the Create tab itself, off screen until the next refresh
                // happened to interleave the other way.
                _state.update { it.copy(installedPlugins = installedStates) }
                recomputeOpenablePlugins(installedStates)
            }
        }

        // Every transfer the reporter knows about, so a button is busy for work this
        // panel did not start. Host-wide where the host has a download center; this
        // plugin's own work on a host that has not got one, which is the most it can
        // know there.
        scope.launch {
            transferReporter.busyIds.collect { ids ->
                _state.update { it.copy(transferringPlugins = ids) }
            }
        }

        // A plugin's panel/tab appears in the registries only once it has registered — well
        // after a freshly installed plugin shows up in the installed list — and disappears
        // again when it is disabled. Follow both registries so the Open button tracks what is
        // actually openable rather than what was openable when the panel was first drawn.
        panelRegistry?.addChangeListener(registryListener)
        tabRegistry?.addChangeListener(registryListener)

        // Collect realtime store changes and auto-refresh (debounced to avoid thundering herd)
        // Debounced per event type, not over the mixed stream. debounce emits only the last event
        // of a burst, and publishing a version produces a plugin_versions INSERT and a plugins
        // UPDATE milliseconds apart - so a single collector drops whichever arrives first, and if
        // PluginChanged lands last the update check never runs for that version. Two collectors
        // stop the triggers cannibalising each other; PluginManagerCore.start() already does this.
        //
        // Silent: someone else publishing a plugin is the most background-y trigger in this file,
        // and it must not clear an error banner raised by something the user actually did.
        scope.launch {
            apiImpl.storeChanges
                .filterIsInstance<StoreChangeEvent.PluginChanged>()
                .debounce(500)
                .collect { refreshStoreInternal(silent = true) }
        }
        scope.launch {
            apiImpl.storeChanges
                .filterIsInstance<StoreChangeEvent.VersionAdded>()
                .debounce(500)
                .collect { checkForUpdatesInternal() }
        }

        // Track realtime connection status (connection itself is owned by PluginManagerCore) and
        // re-sync on *re*connect: a dropped-then-restored socket may have missed VersionAdded
        // events, so pull the catalog + update check whenever we transition back to connected.
        //
        // See [shouldResync] for why the edge is "true after false" and not "first true".
        scope.launch {
            var previous: Boolean? = null
            apiImpl.realtimeClient.isConnected.collect { connected ->
                _state.update { it.copy(realtimeConnected = connected) }
                if (shouldResync(previous, connected)) {
                    refreshStoreInternal(silent = true)
                    checkForUpdatesInternal()
                }
                previous = connected
            }
        }

        // Safety net, and deliberately not gated on realtimeConnected. The original bug was that
        // flag being stuck true while the socket was dead; hanging both recovery paths off it
        // would mean any recurrence disables the net exactly when it is needed. So poll always,
        // and vary the interval rather than the condition.
        //
        // Silent, because while disconnected this runs precisely when the network is down, and an
        // unattended failure must not plant an error banner the user never asked for.
        // See [shouldPoll] for why the tick is the short interval and health is re-read on each.
        scope.launch {
            var ticksSincePoll = 0
            while (true) {
                delay(POLL_TICK_MS)
                ticksSincePoll++
                if (shouldPoll(ticksSincePoll, _state.value.realtimeConnected, HEALTHY_POLL_TICKS)) {
                    ticksSincePoll = 0
                    refreshStoreInternal(silent = true)
                    checkForUpdatesInternal()
                }
            }
        }

        // Initial refresh
        scope.launch {
            refresh()
        }

        // Best-effort permission glossary (name → description) for the MCP
        // dialog. RoleManagementProvider is null for non-admins; leave empty.
        scope.launch {
            runCatching {
                roleManagementProvider?.getAllPermissions()?.getOrNull()?.let { perms ->
                    _state.update {
                        it.copy(
                            permissionDescriptions = perms.associate { it.name to (it.description ?: "") },
                        )
                    }
                }
            }
        }
    }

    /**
     * Select a tab.
     */
    fun selectTab(tab: PluginManagerTab) {
        _state.update { it.copy(currentTab = tab) }
        // Auto-refresh whichever tab shows data that can go stale while the panel sits open.
        // The Updates tab needs this as much as the store: its list is only pushed on panel open
        // and on realtime VersionAdded, so a panel opened before a version was published - with the
        // realtime socket down - would otherwise never re-check from the tab the user is looking at.
        when (tab) {
            PluginManagerTab.AVAILABLE -> refreshStore()
            PluginManagerTab.UPDATES -> refreshUpdates()
            else -> Unit
        }
    }

    /**
     * Re-check for updates, driving the Updates-tab checking indicator. The manual counterpart to
     * the automatic checks on panel open and on realtime `VersionAdded`; both selecting the Updates
     * tab and its Refresh control call this.
     */
    fun refreshUpdates() {
        scope.launch { checkForUpdatesInternal() }
    }

    /**
     * Update search query.
     */
    fun setSearchQuery(query: String) {
        _state.update { it.copy(searchQuery = query) }
    }

    /**
     * Narrow every tab to one organisation, or clear it with null.
     *
     * Deliberately NOT reset when the tab changes. The filter is a statement about what the user
     * is looking for, not about a screen, and clearing it on a tab switch would silently widen the
     * list at the moment they moved from browsing the store to checking what they have installed -
     * which is exactly when comparing the two matters.
     */
    fun setOrgFilter(slug: String?) {
        _state.update { it.copy(orgFilter = slug) }
    }

    /**
     * Refresh all data.
     */
    fun refresh() {
        // Included here, not only at construction: after an admin approves a request the user
        // would otherwise keep the stale call to action for the life of the panel - and this is
        // a system plugin with canUnload:false, so that means until the app restarts.
        refreshOrganisationMembership()

        scope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                // Refresh installed plugins first (needed by checkForUpdates)
                apiImpl.refreshInstalledPlugins()
                // Run store fetch, update check, and admin check in parallel
                coroutineScope {
                    launch { refreshStoreInternal() }
                    launch { checkForUpdatesInternal() }
                    launch {
                        val isAdmin = try {
                            apiImpl.isCurrentUserAdmin()
                        } catch (e: Exception) {
                            false
                        }
                        val canPublishGlobally = try {
                            apiImpl.canPublishGlobally()
                        } catch (e: Exception) {
                            isAdmin
                        }
                        // Plugins installed but hidden from this user for lack of permissions.
                        val inaccessible = try {
                            loaderDelegate?.getInaccessiblePlugins() ?: emptyList()
                        } catch (e: Exception) {
                            emptyList()
                        }
                        _state.update {
                            it.copy(
                                isStoreAdmin = isAdmin,
                                canPublishGlobally = canPublishGlobally,
                                inaccessiblePlugins = inaccessible
                            )
                        }
                    }
                }
                _state.update { it.copy(isLoading = false) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(isLoading = false, error = e.message ?: "Refresh failed")
                }
            }
        }
    }

    /**
     * Refresh store plugins (with loading indicator).
     */
    private fun refreshStore() {
        scope.launch {
            // update rather than a plain write: this brackets a suspending fetch, so the trailing
            // isLoading write is computed from a snapshot taken before it. A poll landing in that
            // window would otherwise have its freshly fetched catalog dropped.
            _state.update { it.copy(isLoading = true, error = null) }
            refreshStoreInternal()
            _state.update { it.copy(isLoading = false) }
        }
    }

    /**
     * Fetch the store catalog. Does not touch the loading state.
     *
     * [silent] leaves [PluginManagerState.error] untouched either way, for refreshes the user did
     * not ask for. Without it a background poll both raises a banner nobody triggered and, on the
     * next success, clears an error some *other* operation (a failed install, say) had set.
     */
    private suspend fun refreshStoreInternal(silent: Boolean = false) {
        val result = api.fetchStorePlugins()
        result.fold(
            onSuccess = { plugins ->
                // Clearing the error on success is the half that was missing: a single failed
                // fetch used to leave the banner up for the life of the panel.
                _state.update {
                    if (silent) it.copy(availablePlugins = plugins)
                    else it.copy(availablePlugins = plugins, error = null)
                }
            },
            onFailure = { e ->
                if (!silent) {
                    _state.update { it.copy(error = e.message ?: "Failed to fetch plugins") }
                }
            }
        )
    }

    /**
     * Refresh the pending-update list.
     *
     * Uses the Result-returning variant so a failed check leaves [PluginManagerState.updates]
     * alone. The plain `checkForUpdates()` reports a failure as an empty map, which a background
     * caller would write straight over the user's pending updates - and the disconnected poll runs
     * exactly when the network is down, so that is the common path rather than an edge.
     *
     * Unlike [refresh] this does not refresh installed plugins first. It works off the cached list
     * on purpose: installs and uninstalls all go through this plugin, so the cache is authoritative,
     * and a background check should not pay for a rescan.
     */
    private suspend fun checkForUpdatesInternal() = updateChecker.check()

    /**
     * Install a plugin from the store.
     */
    /**
     * Whether the current user may install [item] from the store. Mirrors the
     * server-side /download gate (admins bypass; otherwise the JWT must carry the
     * plugin's requiredPermissions; empty = open). Used to gate the Install button.
     */
    fun canInstall(item: PluginStoreItem): Boolean = apiImpl.canInstall(item.requiredPermissions)

    /** Whether the Tool Creator plugin is currently installed. */
    fun isToolCreatorInstalled(): Boolean =
        _state.value.installedPlugins.any { it.pluginId == TOOL_CREATOR_PLUGIN_ID }

    /**
     * Launch Tool Creator's New Tool flow: signal it to open its dialog, then
     * reveal its sidebar panel. Falls back to installing it from the store if
     * it isn't installed yet.
     */
    fun openToolCreator() {
        if (!isToolCreatorInstalled()) {
            installFromRemote(TOOL_CREATOR_PLUGIN_ID)
            return
        }
        scope.launch {
            applicationEventBus?.publish(
                CustomPluginEvent(
                    sourcePluginId = PluginManagerCore.PLUGIN_ID,
                    eventName = TOOL_CREATOR_OPEN_EVENT,
                )
            )
            val wid = windowId
            if (panelEventProvider != null && wid != null) {
                panelEventProvider.openPanel(
                    PanelId(panelId = TOOL_CREATOR_PANEL_ID, defaultOrder = 0, pluginId = "ai.rever.boss"),
                    wid,
                )
            }
        }
    }

    /**
     * Open an installed plugin IN THE MAIN VIEW: its panel as a main-area tab, or its own tab.
     *
     * Which surface belongs to the plugin is resolved against the live registries by
     * [resolveLaunchSurface], not guessed. Matching on the id's `pluginId` field alone is not
     * enough: it DEFAULTS to "ai.rever.boss", and all but a handful of plugins (docker,
     * kubernetes, organisation, dna-origami) leave it there — so an owner-id-only lookup
     * silently found nothing for the great majority and every click fell through to the
     * homepage. See that function for the tiers and why they refuse to guess.
     *
     * A panel plugin goes to the main view three ways, best first: `openPanelAsTab` where the
     * host has it (see [supportsOpenPanelAsTab]), the reflective panel-host tab where it does
     * not (see [panelHostTabInfo]), and a sidebar reveal where neither works. Only the first
     * carries the panel's state across, since it is the host's own move rather than a
     * close-then-reopen. Falls back to [fallbackUrl] when the plugin contributes no surface at all.
     * A disabled plugin has unregistered everything, so this is also what a click on a disabled
     * row does - and when there is no homepage either, the click reports why rather than doing
     * nothing: the whole row is clickable, so silence would be an affordance promising a result
     * it cannot deliver.
     */
    fun openPlugin(pluginId: String, fallbackUrl: String? = null) {
        val wid = windowId
        val name = displayNameOf(pluginId)

        // Surfaced in the error banner rather than logged: this plugin has no logger, and a
        // swallowed throwable here reads to the user as "clicking does nothing".
        var failure: String? = null

        val panel = runCatching {
            resolvePanelFor(pluginId, name)
        }.onFailure { failure = it.message }.getOrNull()
        if (panel != null) {
            val ops = splitViewOperations
            // One value for "can reveal", so the guard and the action cannot drift apart.
            val revealInSidebar: (() -> Unit)? =
                if (wid != null && panelEventProvider != null) {
                    { scope.launch { panelEventProvider.openPanel(panel.id, wid) } }
                } else {
                    null
                }

            // At most two passes. A promote that throws strikes the capability and chooses
            // again, so the degradation follows the SAME tier order as the first choice
            // instead of a second copy of it written inline - it drops to the bridge, not
            // past it to the sidebar. Terminates because canPromote only ever goes true to
            // false, and every other branch returns or breaks.
            var canPromote = ops != null && supportsOpenPanelAsTab(ops)
            while (true) {
                // Built only when it is the route we will take: a reflective constructor call
                // that on a host with the real API is dead weight.
                val hostTab = if (ops != null && !canPromote) panelHostTabInfo(tabRegistry, panel) else null

                when (panelLaunchRoute(canPromote, hostTab != null, revealInSidebar != null)) {
                    // The host's own move (boss-plugin-api 1.0.77 / BossConsole#177): the cached
                    // component is reused, so the panel keeps its state, it is marked hosted-as-tab
                    // so its sidebar icon then focuses this tab, and the sidebar copy is collapsed
                    // without being destroyed. None of that is reachable from the tiers below.
                    PanelLaunchRoute.OPEN_PANEL_AS_TAB -> {
                        val outcome = runCatching { ops?.openPanelAsTab(panel.id) }
                        if (outcome.isSuccess) return
                        // Keep the reason. Falling through with it discarded would end at the
                        // banner's "has no panel or tab to open" for a panel we just resolved -
                        // the one message here whose whole job is to say why nothing happened.
                        failure = outcome.exceptionOrNull()?.message
                        canPromote = false
                    }

                    PanelLaunchRoute.PANEL_HOST_TAB -> {
                        scope.launch {
                            // Collapse the sidebar copy FIRST. The host renders one cached component
                            // per panel and holds it to a single composition; closing also drops that
                            // component, so the tab then builds a fresh one. Opening first would let
                            // the close tear the component out from under the tab we just created.
                            if (panelEventProvider != null && wid != null) {
                                try {
                                    panelEventProvider.closePanel(panel.id, wid)
                                } catch (e: CancellationException) {
                                    // Must propagate, or the openTab below runs on a cancelled scope.
                                    throw e
                                } catch (_: Throwable) {
                                    // Best effort: the tab is the point, and a failed collapse
                                    // leaves a duplicate rather than nothing.
                                }
                            }
                            hostTab?.let { ops?.openTab(it) }
                        }
                        return
                    }

                    // This host cannot host a panel in the main view — reveal it in the sidebar,
                    // which is still opening the plugin, rather than reporting a failure the user
                    // cannot act on.
                    PanelLaunchRoute.SIDEBAR_REVEAL -> {
                        revealInSidebar?.invoke()
                        return
                    }

                    PanelLaunchRoute.NONE -> break
                }
            }
        }

        // Tab-type plugins. createTabInfo returns null unless the plugin opted into the host's
        // New Tab dialog, which is the same "can this be opened cold?" question we are asking -
        // so a null there means there is nothing sensible to open, not that we should force one.
        val opened = runCatching {
            val tabType = resolveTabTypeFor(pluginId, name) ?: return@runCatching false
            val ops = splitViewOperations ?: return@runCatching false
            // No invented window id: the panel branch above declines to act without one, and a
            // tab opened against "" targets a window that does not exist.
            val w = wid ?: return@runCatching false
            val tab = tabType.createTabInfo("", NewTabContext(windowId = w))
                ?: return@runCatching false
            ops.openTab(tab)
            true
        }.onFailure { failure = it.message }.getOrDefault(false)
        if (opened) return

        fallbackUrl?.takeIf { it.isNotBlank() }?.let {
            openUrl(it)
            return
        }

        _state.update {
            it.copy(
                error = failure?.let { "Could not open $name: $it" }
                ?: "$name has no panel or tab to open.",
            )
        }
    }

    /** The registered panel this plugin's Open action targets, or null. */
    private fun resolvePanelFor(pluginId: String, displayName: String) =
        panelRegistry?.getAllPanels()?.let { panels ->
            resolveLaunchSurface(pluginId, displayName, panels) {
                RegisteredSurface(it.id.panelId, it.id.pluginId, it.displayName)
            }
        }

    /** The registered tab type this plugin's Open action targets, or null. */
    private fun resolveTabTypeFor(pluginId: String, displayName: String) =
        tabRegistry?.getAllTabTypes()?.let { types ->
            resolveLaunchSurface(pluginId, displayName, types) {
                RegisteredSurface(it.typeId.typeId, it.typeId.pluginId, it.displayName)
            }
        }

    /**
     * Recompute which installed plugins have something for "Open" to open.
     *
     * Drives whether the Open button is rendered at all, so it deliberately asks the same
     * question [openPlugin] answers — minus the homepage fallback. A tool's Open button must
     * open the tool; a plugin whose only trick is a GitHub page already has an icon for that,
     * and a button that silently browses somewhere would be a different promise.
     *
     * Cheap and synchronous — both registries are in-memory maps — so it can run on every
     * installed-list emission and every registry change.
     */
    private fun recomputeOpenablePlugins(
        installed: List<InstalledPluginState> = _state.value.installedPlugins
    ) {
        // A panel reaches the main view through splitViewOperations, and the sidebar through
        // the panel event provider — either route counts as openable, since openPlugin tries
        // the first and falls back to the second.
        val canOpenPanels = splitViewOperations != null || (panelEventProvider != null && windowId != null)
        val canOpenTabs = splitViewOperations != null && windowId != null
        val openable = runCatching {
            installed.mapNotNullTo(mutableSetOf()) { plugin ->
                // The Toolbox's own entry is skipped: you are looking at that panel right now,
                // so its Open button could only ever no-op.
                if (plugin.pluginId == PluginManagerCore.PLUGIN_ID) return@mapNotNullTo null
                val hasPanel = canOpenPanels && resolvePanelFor(plugin.pluginId, plugin.displayName) != null
                // createTabInfo is NOT called here — it can build state, and probing every
                // installed plugin on every registry change to decide a button's visibility
                // would be a side effect nobody asked for. openPlugin still handles a null
                // from it by falling through, so at worst the button falls back to the
                // homepage for a tab type that declines to open cold.
                val hasTab = canOpenTabs && resolveTabTypeFor(plugin.pluginId, plugin.displayName) != null
                plugin.pluginId.takeIf { hasPanel || hasTab }
            }
        }.getOrDefault(emptySet())
        if (openable != _state.value.openablePlugins) {
            // update for the same reason as the installed-plugins write above: registry changes
            // land concurrently with the membership read.
            _state.update { it.copy(openablePlugins = openable) }
        }
    }

    /** Friendly name for an installed plugin id, falling back to the id itself. */
    private fun displayNameOf(pluginId: String): String =
        _state.value.installedPlugins.find { it.pluginId == pluginId }?.displayName ?: pluginId

    /**
     * Load whether the user belongs to any organisation, and whether they have a request pending.
     *
     * Best effort and deliberately quiet: any failure leaves `membership` null, which shows the
     * section in its "checking" state rather than asserting anything. Claiming "you are not a
     * member of any organisation" because a read failed would be a sentence the reader can see is
     * wrong.
     */
    fun refreshOrganisationMembership() {
        val supabase = supabaseDataProvider ?: return
        val generation = organisationReadGeneration.incrementAndGet()
        scope.launch {
            // CONCURRENT, not sequential. The two reads are independent, and awaiting them in
            // turn put a second full round trip in front of `membership` and `publishTargets`
            // for every user on every refresh - including publishers, who will never request an
            // organisation but whose publish picker waits on `publishTargets`. Cost is now the
            // slower of the two rather than their sum.
            //
            // runCatching around each, because rpc() can THROW rather than return a failed
            // Result (serialization, cancellation, a transport that does not wrap). The KDoc
            // above promises this is quiet; without the catch it takes the coroutine down.
            val (raw, requests) = coroutineScope {
                val orgs = async {
                    runCatching {
                        supabase.rpc("get_my_organisations", "{}").getOrNull()
                    }.getOrNull()
                }
                // Asked UNCONDITIONALLY. It used to be skipped for a member, on the grounds that
                // a member could not reach the request branch anyway - and once they can,
                // skipping it means a member who has already submitted a request is offered the
                // button again and gets "already in use" for their trouble.
                //
                // A reviewer holding organisation.approve gets the WHOLE queue here and
                // parsePendingRequest discards it, so this is a payload that grows with the
                // queue for them. Acceptable: the RPC is already theirs to call and the read is
                // off the critical path now. TODO: pass a caller-scoped flag if the server ever
                // grows one.
                val pendingQueue = async {
                    runCatching {
                        supabase.rpc(
                            "list_organisation_requests",
                            """{"p_status":"pending"}""",
                        ).getOrNull()
                    }.getOrNull()
                }
                orgs.await() to pendingQueue.await()
            }

            val membership = parseMembership(raw)
            // Same response, second question. get_my_organisations already projects can_publish
            // per row, so the publish picker costs no extra round trip - and cannot disagree with
            // the membership shown beside it, since both are read from one answer.
            val targets = parsePublishTargets(raw)
            val pending = parsePendingRequest(requests)

            // update, and the CAS retry is the point: everything the panel-open path writes
            // lands concurrently with this, and a plain read-modify-write in either direction
            // discards whatever the other one had just published. `it` inside the block is the
            // freshly-read snapshot on every attempt, so retainPendingRequest compares against
            // the value that actually won.
            _state.update {
                // The staleness check lives INSIDE the CAS. Outside it, a submission landing
                // between the check and the write bumped the generation too late to be seen, and
                // this older read still published - clearing the optimistic hasPendingOrgRequest
                // and re-offering the button. Here the window is the CAS itself.
                if (organisationReadGeneration.get() != generation) return@update it
                it.copy(
                    // Retained on an inconclusive read rather than written over. parseMembership
                    // returns null for a transport failure the same as for a refusal, so writing
                    // it unconditionally let one blip take a member from ACTIVE to "we don't
                    // know" - dropping their Open Organisation button. Same "unknown is not no"
                    // rule as retainPendingRequest.
                    membership = membership ?: it.membership,
                    publishTargets = targets,
                    organisationReadCompleted = true,
                    // Retained only when the read was INCONCLUSIVE. A confident `false` DOES
                    // clear it, deliberately - see retainPendingRequest, which explains why the
                    // monotonic version of this locked a user out after a rejection.
                    hasPendingOrgRequest = retainPendingRequest(it.hasPendingOrgRequest, pending),
                )
            }
        }
    }

    fun dismissOrganisationRequest() {
        _state.update { it.copy(organisationRequestOpen = false, organisationRequestError = null) }
    }

    /**
     * Submit a request for a new organisation.
     *
     * Validation runs server-side regardless; the client checks first only so a
     * typo is a message under the field rather than a round trip. The reserved
     * slug and collision rules are the server's alone - a slug like `boss`
     * would derive `boss_admin`, an existing global role, and only the database
     * knows the full list.
     */
    fun submitOrganisationRequest(
        slug: String,
        name: String,
        description: String,
        justification: String,
        domain: String,
        website: String,
    ) {
        val supabase = supabaseDataProvider ?: return
        _state.update { it.copy(organisationRequestBusy = true, organisationRequestError = null) }

        scope.launch {
            // Wrapped, because everything that clears `busy` lives on the success and failure
            // paths only. An rpc() that THREW left the dialog showing "Sending..." with both of
            // its exits disabled - permanently unclosable short of shutting the panel.
            try {
                val params =
                    buildJsonObject {
                    put("p_slug", slug.trim())
                    put("p_name", name.trim())
                    if (description.isNotBlank()) put("p_description", description.trim())
                    if (justification.isNotBlank()) put("p_justification", justification.trim())
                    // Omitted rather than sent empty: the server treats NULL as "not
                    // supplied" and an empty string would fail its format check.
                    if (domain.isNotBlank()) put("p_domain", domain.trim().lowercase())
                    if (website.isNotBlank()) put("p_website", website.trim())
                }.toString()

                val raw = supabase.rpc("submit_organisation_request", params).getOrNull()
                val error = submitRequestError(raw)

                if (error != null) {
                    _state.update {
                        it.copy(
                            organisationRequestBusy = false,
                            organisationRequestError = error,
                        )
                    }
                    return@launch
                }

                _state.update {
                    it.copy(
                        organisationRequestBusy = false,
                        organisationRequestOpen = false,
                        organisationRequestError = null,
                        // Optimistic, and it closes a real window: without it the request stays
                        // AVAILABLE and enabled for the length of the refresh below, so the user
                        // can reopen the dialog and submit again - and the second attempt
                        // returns the "already exists" refusal this state exists to prevent.
                        hasPendingOrgRequest = true,
                    )
                }
                // The request is pending, not approved. Refreshing is what turns the control into
                // "Request pending review"; without it the button is byte-for-byte unchanged
                // after a submission and the natural response is to submit again.
                refreshOrganisationMembership()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Must propagate, or a cancelled scope leaks this coroutine.
                _state.update { it.copy(organisationRequestBusy = false) }
                throw e
            } catch (_: Throwable) {
                _state.update {
                    it.copy(
                        organisationRequestBusy = false,
                        organisationRequestError = "Could not send the request. Please try again.",
                    )
                }
            }
        }
    }

    /** Is the Organisation plugin installed in this host? */
    fun isOrganisationPluginInstalled(): Boolean =
        _state.value.installedPlugins.any { it.pluginId == OrganisationPlugin.PLUGIN_ID }

    /**
     * Open the request-an-organisation form.
     *
     * In-app, NOT a web page. `submit_organisation_request` is authenticated-only, and the
     * handoff-token mechanism that authenticates the other organisation web pages is org-scoped -
     * a user with no organisation has nothing to hand off for, so a web form could not
     * authenticate at all.
     *
     * Gated on nothing but the provider. The button that calls this is already disabled in every
     * state that has nothing to do ([orgRequestEnabled]), and re-deriving that here would be a
     * second copy of the rule for a control the user cannot press.
     */
    fun onRequestOrganisation() {
        if (!organisationServiceAvailable) return
        _state.update {
            it.copy(organisationRequestOpen = true, organisationRequestError = null)
        }
    }

    /**
     * Take the member route into the Organisation plugin: install it, or open its panel.
     *
     * Mirrors openToolCreator, including the install branch -- there is no point opening a panel
     * that does not exist yet.
     */
    fun onOrganisationAccess() {
        when (orgAccessRoute(_state.value.membership, isOrganisationPluginInstalled())) {
            OrgAccess.INSTALL_PLUGIN ->
                installFromRemote(OrganisationPlugin.PLUGIN_ID)

            OrgAccess.OPEN -> {
                val wid = windowId
                // openPanel is suspend, so it needs a scope -- same shape as
                // openToolCreator.
                if (panelEventProvider != null && wid != null) {
                    scope.launch {
                        panelEventProvider.openPanel(
                            PanelId(
                                panelId = OrganisationPlugin.PANEL_ID,
                                defaultOrder = 0,
                                // The plugin's own id, NOT the "ai.rever.boss" default: the
                                // host matches panel-open events on panelId AND pluginId, and
                                // the Organisation panel registers under its real id.
                                // Defaulting here would silently never match, and the event
                                // would be dropped as "panel never registered".
                                pluginId = OrganisationPlugin.PLUGIN_ID,
                            ),
                            wid,
                        )
                    }
                }
            }

            // Not a member, or not known yet: no access button was rendered to reach this.
            null -> Unit
        }
    }

    fun installFromRemote(pluginId: String) {
        scope.launch {
            _state.update { it.copy(busyPlugins = it.busyPlugins + pluginId, error = null) }

            // Friendly name for the bottom-bar progress row (the API only gets the id).
            _state.value.availablePlugins.find { it.pluginId == pluginId }?.displayName
                ?.let { apiImpl.downloadNames.hint(pluginId, it) }

            val result = api.installPlugin(pluginId)
            when (result) {
                is InstallResult.Success -> {
                    apiImpl.refreshInstalledPlugins()
                    refreshStoreInternal()
                    _state.update { it.copy(busyPlugins = it.busyPlugins - pluginId) }
                }
                // The four failure-ish variants share one decision with every other button.
                // They used to be spelled out here with their own wording, which is how the
                // busiest Install button in the app came to disagree with the canonical
                // answer about what AlreadyInstalled means.
                else -> {
                    _state.update {
                        it.copy(
                            busyPlugins = it.busyPlugins - pluginId,
                            error = outcomeErrorFor(result, PluginAction.INSTALL),
                        )
                    }
                }
            }
        }
    }

    /**
     * Install a plugin from a file picker.
     * Note: File picker is not available in dynamic plugin context,
     * but we include this for API compatibility with bundled plugin.
     */
    fun installFromFilePicker() {
        // File picker not available in dynamic plugin context
        _state.update {
            it.copy(
                error = "File picker not available. Use GitHub URL instead.",
            )
        }
    }

    /**
     * Install a plugin from a GitHub URL.
     */
    fun installFromGitHub(githubUrl: String) {
        scope.launch {
            _state.update { it.copy(isLoading = true, error = null) }

            val result = api.installFromGitHub(githubUrl)
            when (result) {
                is InstallResult.Success -> {
                    // Refresh installed plugins after successful install
                    apiImpl.refreshInstalledPlugins()
                    _state.update { it.copy(isLoading = false) }
                }
                // One decision point for every non-Success outcome. The bespoke "Download
                // failed" / "Load failed" prefixes that used to sit here lost nothing worth
                // keeping - the cause is in the error text either way - and having them meant
                // this `when` had its own idea of which variants matter, which is how
                // VersionConflict came to say nothing at all.
                else -> {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            error = outcomeErrorFor(result, PluginAction.INSTALL),
                        )
                    }
                }
            }
        }
    }

    /**
     * Uninstall a plugin.
     */
    fun uninstallPlugin(pluginId: String) {
        scope.launch {
            _state.update { it.copy(busyPlugins = it.busyPlugins + pluginId, error = null) }

            val result = api.uninstallPlugin(pluginId)
            when (result) {
                is UninstallResult.Success -> {
                    _state.update { it.copy(busyPlugins = it.busyPlugins - pluginId) }
                }
                is UninstallResult.NotFound -> {
                    _state.update {
                        it.copy(
                            busyPlugins = it.busyPlugins - pluginId,
                            error = "Plugin not found: ${result.pluginId}",
                        )
                    }
                }
                is UninstallResult.CannotUnload -> {
                    _state.update {
                        it.copy(
                            busyPlugins = it.busyPlugins - pluginId,
                            error = "Cannot uninstall: ${result.reason}",
                        )
                    }
                }
                is UninstallResult.Failed -> {
                    _state.update {
                        it.copy(
                            busyPlugins = it.busyPlugins - pluginId,
                            error = uninstallFailureNotice(result),
                        )
                    }
                }
            }
        }
    }

    /**
     * Update a single plugin.
     */
    fun updatePlugin(pluginId: String) {
        scope.launch {
            _state.update { it.copy(busyPlugins = it.busyPlugins + pluginId, error = null) }

            val result = api.updatePlugin(pluginId)
            when (result) {
                is InstallResult.Success -> {
                    // Hoisted: buildPostUpdatePrompt RELOADS plugins, and an update block re-runs
                    // whenever the CAS loses a race - which would reload them twice.
                    val prompt = buildPostUpdatePrompt(listOf(pluginId))
                    // `updates` is filtered INSIDE the block, from the snapshot the CAS is about
                    // to write against. Snapshotting it before the suspending call above and
                    // writing that back discarded anything checkForUpdatesInternal published in
                    // between - the same stale-write-back shape as the membership reset, on a
                    // different field. `s` is named because `it` is taken by the inner filter.
                    _state.update { s ->
                        s.copy(
                            busyPlugins = s.busyPlugins - pluginId,
                            updates = s.updates.filter { it.pluginId != pluginId },
                            postUpdatePrompt = prompt,
                        )
                    }
                }
                else -> {
                    _state.update {
                        it.copy(
                            busyPlugins = it.busyPlugins - pluginId,
                            error = outcomeErrorFor(result, PluginAction.UPDATE),
                        )
                    }
                }
            }
        }
    }

    /**
     * Open the version-history / downgrade sheet for a plugin and load its
     * published versions (each tagged with IPC compatibility).
     */
    fun openVersions(pluginId: String, displayName: String, installedVersion: String?) {
        _state.update {
            it.copy(
                versionSheet = VersionSheetState(
                    pluginId = pluginId,
                    displayName = displayName,
                    installedVersion = installedVersion,
                ),
            )
        }
        scope.launch {
            val result = api.fetchPluginVersions(pluginId)
            // The staleness guard lives INSIDE the block. Reading versionSheet first and writing
            // in a separate CAS left a check-then-act window: a closeVersions() landing between
            // the two put the dismissed sheet back on screen, and a second openVersions for
            // another plugin put it back pointing at the wrong one.
            _state.update { s ->
                val sheet = s.versionSheet
                if (sheet?.pluginId != pluginId) return@update s
                s.copy(
                    versionSheet = result.fold(
                        onSuccess = { sheet.copy(isLoading = false, versions = it) },
                        onFailure = {
                            sheet.copy(
                                isLoading = false,
                                error = it.message ?: "Failed to load versions",
                            )
                        },
                    ),
                )
            }
        }
    }

    fun closeVersions() {
        _state.update { it.copy(versionSheet = null) }
    }

    /**
     * Install (downgrade/upgrade to) a specific version. Incompatible versions
     * are gated in the API; the UI also disables their buttons.
     */
    fun installVersion(pluginId: String, version: String) {
        scope.launch {
            _state.update { it.copy(busyPlugins = it.busyPlugins + pluginId, error = null) }
            val result = api.installVersion(pluginId, version)
            // Hoisted out of the update block below: buildPostUpdatePrompt suspends and has
            // side effects, and an update block can run more than once when the CAS retries.
            // Version changes of system/locked plugins land on disk only; hot-reload (or
            // prompt) so the chosen version actually runs.
            val prompt =
                if (result is InstallResult.Success) buildPostUpdatePrompt(listOf(pluginId))
                else null
            _state.update {
                val base = it.copy(busyPlugins = it.busyPlugins - pluginId)
                when (result) {
                    is InstallResult.Success -> base.copy(
                        versionSheet = null,
                        postUpdatePrompt = prompt
                    )
                    // Covers VersionConflict too, which used to fall into an `else` and say
                    // nothing: the version sheet is the one surface where a conflict is most
                    // likely.
                    else -> base.copy(error = outcomeErrorFor(result, PluginAction.INSTALL))
                }
            }
        }
    }

    /**
     * Update all plugins.
     */
    fun updateAllPlugins() {
        scope.launch {
            _state.update { it.copy(isLoading = true, error = null) }

            val updates = _state.value.updates.toList()
            // Display name to reason, so the banner can say why and not only which. One list
            // rather than parallel accumulators of names and ids, matching UpdatePromptService.
            val failed = mutableListOf<Pair<String, String>>()
            val succeeded = mutableListOf<String>()
            val competing = mutableListOf<String>()
            val alreadyCurrent = mutableListOf<String>()

            for (update in updates) {
                val result = api.updatePlugin(update.pluginId)
                // One definition of "failed", shared with the single-row button. This used to
                // list the variants itself and counted a VersionConflict as neither a success
                // nor a failure, so it vanished from both the banner and the tally.
                val reason = failureReasonFor(result, PluginAction.UPDATE)
                if (reason != null) {
                    failed.add(update.displayName to reason)
                } else if (result is InstallResult.Success) {
                    succeeded.add(update.pluginId)
                } else if (result.wasBusy()) {
                    competing.add(update.displayName)
                } else if (result is InstallResult.AlreadyInstalled) {
                    alreadyCurrent.add(update.pluginId)
                }
            }

            // Hoisted out of the update block: buildPostUpdatePrompt RELOADS plugins, and an
            // update block re-runs whenever the CAS loses a race - which would reload them twice.
            val prompt = buildPostUpdatePrompt(succeeded)
            _state.update {
                it.copy(
                    isLoading = false,
                    error = updateAllError(failed, competing),
                    // Clearing this outright named a plugin in the banner and took its Update
                    // button away in the same breath, leaving no action for the one thing it
                    // had reported.
                    updates = remainingUpdates(it.updates, (succeeded + alreadyCurrent).toSet()),
                    postUpdatePrompt = prompt,
                )
            }
        }
    }

    /**
     * Apply what can be applied and build the post-update prompt for the given
     * just-updated plugins, or null if nothing further is needed. Decision
     * logic is shared with the background update toast flow via
     * [buildUpdateApplyPlan]. Hot-reloadable system/locked plugins are
     * reloaded here directly (no prompt); only a failed reload falls back to
     * the restart prompt.
     */
    private suspend fun buildPostUpdatePrompt(pluginIds: List<String>): PostUpdatePrompt? {
        return when (val plan = buildUpdateApplyPlan(pluginIds, loaderDelegate)) {
            is UpdateApplyPlan.Reload -> {
                // Toolbox last, and unreported: reloading it cancels this coroutine, so its
                // cancellation is the success path rather than a failure. See `selfLast`.
                val (others, includesSelf) = selfLast(plan.pluginIds)
                val failed = others.filter { id ->
                    runCatching { loaderDelegate?.reloadPlugin(id) }.getOrNull() == null
                }
                if (includesSelf && failed.isEmpty()) {
                    loaderDelegate?.reloadPlugin(TOOLBOX_PLUGIN_ID)
                    return null
                }
                if (failed.isEmpty()) null
                else PostUpdatePrompt(
                    pluginIds = failed,
                    displayName = plan.displayName,
                    kind = PostUpdatePrompt.Kind.RESTART
                )
            }
            is UpdateApplyPlan.SwapApiLayer -> PostUpdatePrompt(
                pluginIds = pluginIds,
                displayName = plan.displayName,
                kind = PostUpdatePrompt.Kind.API_SWAP,
                apiJarPath = plan.jarPath
            )
            is UpdateApplyPlan.Restart -> PostUpdatePrompt(
                pluginIds = plan.pluginIds,
                displayName = plan.displayName,
                kind = PostUpdatePrompt.Kind.RESTART
            )
            is UpdateApplyPlan.Reset -> PostUpdatePrompt(
                pluginIds = plan.pluginIds,
                displayName = plan.displayName,
                kind = PostUpdatePrompt.Kind.RESET,
                instanceCount = plan.instanceCount
            )
            is UpdateApplyPlan.None -> null
        }
    }

    /** Confirm the post-update prompt: reset the affected plugins' running instances. */
    fun confirmResetInstances() {
        val prompt = _state.value.postUpdatePrompt ?: return
        _state.update { it.copy(postUpdatePrompt = null) }
        scope.launch {
            // Toolbox last: resetting it disposes this plugin and cancels this coroutine, so any
            // id after it would never be reset. See `selfLast`.
            val (others, includesSelf) = selfLast(prompt.pluginIds)
            others.forEach { id ->
                runCatching { loaderDelegate?.resetPluginInstances(id) }
            }
            if (includesSelf) loaderDelegate?.resetPluginInstances(TOOLBOX_PLUGIN_ID)
        }
    }

    /** Confirm the post-update prompt: restart the BOSS application. */
    fun confirmRestartApplication() {
        _state.update { it.copy(postUpdatePrompt = null) }
        loaderDelegate?.restartApplication()
    }

    /** Confirm the post-update prompt: hot-swap the API layer (reloads every plugin). */
    fun confirmApiSwap() {
        val prompt = _state.value.postUpdatePrompt ?: return
        _state.update { it.copy(postUpdatePrompt = null) }
        val jarPath = prompt.apiJarPath ?: return
        scope.launch {
            // Loading the newer api jar triggers the host's detached API-layer
            // swap, which unloads THIS plugin mid-flight — the reloaded Toolbox
            // comes back fresh, so there is no state to update here.
            runCatching { loaderDelegate?.loadPlugin(jarPath) }
        }
    }

    /** Dismiss the post-update prompt without resetting/restarting. */
    fun dismissPostUpdatePrompt() {
        _state.update { it.copy(postUpdatePrompt = null) }
    }

    /**
     * Toggle plugin enabled state.
     */
    fun togglePluginEnabled(pluginId: String, enabled: Boolean) {
        scope.launch {
            _state.update { it.copy(busyPlugins = it.busyPlugins + pluginId, error = null) }

            if (enabled) {
                api.enablePlugin(pluginId)
            } else {
                api.disablePlugin(pluginId)
            }

            _state.update { it.copy(busyPlugins = it.busyPlugins - pluginId) }
        }
    }

    /**
     * Open a URL in the browser.
     */
    fun openUrl(url: String) {
        if (url.isNotBlank()) {
            onOpenUrl?.invoke(url)
        }
    }

    /**
     * Open a plugin's web page, signed in where that is possible.
     *
     * WHY A TOKEN AT ALL. The page is served by an edge function and decides what to show from the
     * session it holds, so opening it with none renders the public view - and an administrator
     * clicking their own organisation's plugin got a read-only page with no visibility control.
     * A handoff token is how these pages are entered from the app; the page exchanges it for a
     * session, strips it from the URL, and then decides admin-ness SERVER-SIDE. Nothing here
     * asserts any authority, and the token is single-use and short-lived.
     *
     * MINTING IS MEMBERS-ONLY, so a non-member gets none and sees the public page. That is the
     * right answer rather than a degraded one, and it is why every failure below simply opens
     * without a token instead of reporting anything: there is nothing wrong for the reader to fix.
     */
    fun openPluginPage(
        pluginId: String,
        orgSlug: String,
        orgId: String,
        installed: Boolean?,
    ) {
        val plain = PluginPageUrl.forPlugin(orgSlug, pluginId, installed = installed) ?: return
        val supabase = supabaseDataProvider
        if (supabase == null || orgId.isBlank()) {
            openUrl(plain)
            return
        }

        scope.launch {
            // runCatching, because rpc() can THROW rather than return a failed Result - the same
            // reason refreshOrganisationMembership catches. A throw here would take the coroutine
            // down and the page would never open at all, which is worse than opening it signed out.
            val raw =
                runCatching {
                    supabase.rpc(
                        "mint_organisation_handoff_token",
                        // Built through the JSON encoder rather than string interpolation. orgId
                        // comes from a catalogue row, not a literal, and this VM's other RPC calls
                        // pass hand-written JSON - which is fine until one of them carries a value
                        // somebody else chose.
                        buildJsonObject {
                            put("p_org_id", orgId)
                            put("p_purpose", "org_view")
                        }.toString(),
                    ).getOrNull()
                }.getOrNull()

            val token = parseHandoffToken(raw)
            openUrl(
                PluginPageUrl.forPlugin(orgSlug, pluginId, installed = installed, handoffToken = token)
                    ?: plain,
            )
        }
    }

    /**
     * Delete a plugin from the store (admin only).
     */
    fun deleteFromStore(pluginId: String) {
        scope.launch {
            _state.update { it.copy(busyPlugins = it.busyPlugins + pluginId, error = null) }
            val result = api.deleteFromStore(pluginId)
            result.fold(
                onSuccess = {
                    val storeResult = api.fetchStorePlugins()
                    storeResult.fold(
                        onSuccess = { plugins ->
                            _state.update {
                                it.copy(
                                    availablePlugins = plugins,
                                    busyPlugins = it.busyPlugins - pluginId,
                                )
                            }
                        },
                        onFailure = {
                            _state.update { it.copy(busyPlugins = it.busyPlugins - pluginId) }
                        }
                    )
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            busyPlugins = it.busyPlugins - pluginId,
                            error = e.message ?: "Failed to delete plugin",
                        )
                    }
                }
            )
        }
    }

    /**
     * Fetch plugin JAR from GitHub release for publishing.
     */
    fun fetchFromGitHubForPublish(
        url: String,
        onProgress: (Float) -> Unit,
        onStatus: (String) -> Unit,
        onSuccess: (jarPath: String, manifest: ExtractedManifest) -> Unit,
        onError: (String) -> Unit
    ) {
        scope.launch {
            api.fetchFromGitHubForPublish(url, onProgress, onStatus, onSuccess, onError)
        }
    }

    /**
     * Open file picker to select a plugin JAR file.
     */
    fun browseForPluginJar(onResult: (String?) -> Unit) {
        scope.launch {
            api.browseForPluginJar(onResult)
        }
    }

    /**
     * Extract manifest from a JAR file.
     */
    fun extractManifest(jarPath: String, onResult: (ExtractedManifest?) -> Unit) {
        scope.launch {
            api.extractManifest(jarPath, onResult)
        }
    }

    /**
     * Publish a plugin to the store.
     */
    fun publishPlugin(
        jarPath: String,
        pluginId: String,
        displayName: String,
        version: String,
        homepageUrl: String,
        authorName: String,
        description: String?,
        changelog: String?,
        tags: List<String>,
        iconUrl: String?,
        pluginType: String,
        apiVersion: String,
        minBossVersion: String,
        orgId: String? = null,
        onProgress: (Float) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        scope.launch {
            api.publishPlugin(
                jarPath = jarPath,
                pluginId = pluginId,
                displayName = displayName,
                version = version,
                homepageUrl = homepageUrl,
                authorName = authorName,
                description = description,
                changelog = changelog,
                tags = tags,
                iconUrl = iconUrl,
                pluginType = pluginType,
                apiVersion = apiVersion,
                minBossVersion = minBossVersion,
                orgId = orgId,
                onProgress = onProgress,
                onSuccess = onSuccess,
                onError = onError
            )
        }
    }

    /**
     * Clear error message.
     */
    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    /**
     * Dispose resources. Cancels this ViewModel's collectors only — the shared
     * API impl and realtime client are owned by [PluginManagerCore] and keep
     * running so background update detection survives panel close.
     */
    fun dispose() {
        panelRegistry?.removeChangeListener(registryListener)
        tabRegistry?.removeChangeListener(registryListener)
        scope.cancel()
    }

    companion object {
        const val TOOL_CREATOR_PLUGIN_ID = "ai.rever.boss.plugin.dynamic.toolcreator"
        const val TOOL_CREATOR_PANEL_ID = "tool-creator"
        /** Must match ToolCreatorDynamicPlugin.OPEN_NEW_TOOL_EVENT. */
        const val TOOL_CREATOR_OPEN_EVENT = "open-new-tool"

        /**
         * Poll cadence while realtime is disconnected, and the granularity at which the safety
         * net re-reads whether it still is.
         */
        private const val POLL_TICK_MS = 5 * 60_000L

        /**
         * Ticks between polls while realtime reports healthy, so every half hour. Realtime should
         * make those redundant, which is the point: this is the backstop for realtime being wrong
         * about itself, and it trades one fetch per half hour for staleness that no longer needs
         * an app restart to clear.
         */
        private const val HEALTHY_POLL_TICKS = 6
    }
}

/**
 * Which button an [InstallResult] came back to, for [outcomeErrorFor].
 *
 * The label differs, but so does the meaning of one variant - see `AlreadyInstalled` there - so
 * this is not just a message prefix.
 */
internal enum class PluginAction(val label: String) {
    INSTALL("Install"),
    UPDATE("Update"),
}

/**
 * Why an outcome failed, with **no verb attached**, or null when it is not a failure.
 *
 * Split from [outcomeErrorFor] so a caller reporting on several plugins at once can compose the
 * cause into its own sentence instead of nesting a whole "Update failed: ..." inside one.
 * `updateAllPlugins` used to name the plugin and never the reason, which is the same silence
 * this change is about, one level up.
 *
 * **Exhaustive over [InstallResult] with no `else`**, because the bug being fixed was a missing
 * branch rather than a wrong one: `LoadFailed` fell into an `else` that cleared the spinner and
 * set no error, so a refused update was indistinguishable from a button that was never wired up.
 * An `else` would let the next variant added to the sealed class go silent the same way.
 */
internal fun failureReasonFor(
    result: InstallResult,
    action: PluginAction,
): String? =
    when (result) {
        is InstallResult.Success -> null
        is InstallResult.AlreadyInstalled ->
            when (action) {
                // Checked before any work happens, so nothing failed. It is still worth a word -
                // see [outcomeErrorFor] - but it is not a failure and must not be counted as one.
                PluginAction.INSTALL -> null
                // Only identity/version checks produce this; loader refusals remain failures.
                // The host may finish the same update before Toolbox acquires its lease.
                PluginAction.UPDATE -> null
            }
        // A cancel is an answer, not a fault: the user pressed Cancel in the download
        // dialog. Answered here rather than at each button so the Update All banner
        // does not count it as a failure either.
        is InstallResult.DownloadFailed -> result.error.takeIf { !result.wasCancelled() && !result.wasBusy() }
        is InstallResult.LoadFailed -> result.error
        // Not currently produced anywhere - nothing in PluginManagerAPIImpl constructs it, and
        // the IPC gate reports DownloadFailed instead. Handled because the sealed class allows
        // it and a future producer must not land back in a silent branch.
        is InstallResult.VersionConflict ->
            "needs version ${result.required}, but ${result.available} is available"
    }

/**
 * The message a single-plugin Install or Update button shows, or null for nothing to say.
 *
 * Every one of the five call sites routes through this, including the store tab's Install
 * button - which used to hand-roll all five branches with its own wording, so the canonical
 * decision and the highest-traffic button could disagree about the same outcome.
 */
internal fun outcomeErrorFor(
    result: InstallResult,
    action: PluginAction,
): String? {
    // Not a failure, so it has no reason - but the user pressed a button and nothing happened,
    // which is the shape of bug this whole change exists to stop. Wording kept from
    // installFromRemote, which has always said exactly this.
    if (result.wasBusy()) return INSTALL_BUSY_NOTICE
    if (result is InstallResult.AlreadyInstalled && action == PluginAction.UPDATE) {
        return ALREADY_CURRENT_PREFIX + result.currentVersion + ")"
    }
    if (result is InstallResult.AlreadyInstalled && action == PluginAction.INSTALL) {
        return ALREADY_INSTALLED_PREFIX + result.currentVersion + ")"
    }
    return failureReasonFor(result, action)?.let { reason -> "${action.label} failed: $reason" }
}

/**
 * The banner for a whole Update All run, or null when everything worked.
 *
 * Takes display-name-to-reason pairs. Naming the plugins without their causes was the old
 * behaviour and is what this exists to correct.
 */
internal fun updateAllError(
    failures: List<Pair<String, String>>,
    competing: List<String> = emptyList(),
): String? {
    val failure = when (failures.size) {
        0 -> null
        1 -> "Failed to update ${failures[0].first}: ${failures[0].second}"
        else -> "Failed to update: " + failures.joinToString(", ") { "${it.first} (${it.second})" }
    }
    val busy = competing.takeIf { it.isNotEmpty() }
        ?.let { competingInstallNotice(it.joinToString(", ")) }
    return listOfNotNull(failure, busy).takeIf { it.isNotEmpty() }?.joinToString("\n")
}

/**
 * The update rows that survive a run: drop what actually succeeded, keep everything else.
 *
 * Deliberately the inverse of "keep the ones we saw fail". The failure list is built from a
 * snapshot taken before the loop, while `updates` is re-read after it and the background poller
 * can write that field while the loop is suspended on network I/O - so filtering by the failed
 * set silently discards any row that arrived mid-run.
 */
internal fun remainingUpdates(
    current: List<UpdateInfo>,
    succeeded: Set<String>,
): List<UpdateInfo> = current.filterNot { it.pluginId in succeeded }
