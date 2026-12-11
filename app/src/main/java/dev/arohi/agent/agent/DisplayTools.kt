package dev.arohi.agent.agent

import dev.arohi.agent.data.ArohiJson
import dev.arohi.agent.overlay.DisplayKind
import dev.arohi.agent.overlay.DisplayTab
import dev.arohi.agent.overlay.Frame
import dev.arohi.agent.overlay.MAX_DISPLAY_TABS
import dev.arohi.agent.overlay.ScreenFacts
import dev.arohi.agent.overlay.ScreenMode
import dev.arohi.agent.overlay.TabReport
import dev.arohi.agent.overlay.Workspace
import dev.arohi.agent.overlay.WorkspaceException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

const val DISPLAY_TOOLS_OWNER = "display"
private const val LOAD_WAIT_MILLIS = 20_000L
private const val SCREEN_WAIT_MILLIS = 3_000L
private const val SCRIPT_SETTLE_MILLIS = 500L
private const val MAX_TEXT_CHARS = 8_000
private const val MAX_SOURCE_CHARS = 400_000
private const val USER_HAS_CONTROL = "The user has taken over the display, so the app does not let you change it. " +
    "Only the user can give it back: by the button on the display, or by allowing display_manage take_control."

/** Lets the agent show things in the floating display and work inside its pages. */
fun displayTools(
    workspace: Workspace,
    canDraw: () -> Boolean,
): List<AgentTool> {
    fun mustHaveControl() {
        if (workspace.state.value.userControl) throw ToolException(USER_HAS_CONTROL)
    }

    fun tabOf(args: JsonObject): DisplayTab {
        val state = workspace.state.value
        val id = args.integer("tab") ?: state.selected ?: throw ToolException("The display has no open tab")
        return state.tabs.firstOrNull { it.id == id } ?: throw ToolException("The display has no tab $id")
    }

    suspend fun awaitScreen(wanted: (ScreenFacts) -> Boolean): ScreenFacts =
        withTimeoutOrNull(SCREEN_WAIT_MILLIS) { workspace.screen.first(wanted) } ?: workspace.screen.value

    /** Runs [body] as a function body in the tab's page and gives back what it returned. */
    suspend fun runIn(tab: DisplayTab, body: String): JsonElement {
        if (!tab.kind.isPage) throw ToolException("Tab ${tab.id} is ${tab.kind.label}, not a page, so nothing can be run in it")
        val run = workspace.evaluate ?: throw ToolException("The display window is not running")
        val script = "(function(){try{$body}catch(e){return {script_error:String(e)}}})()"
        val text = run(tab.id, script) ?: throw ToolException("Tab ${tab.id} has no page on the screen")
        val result = try {
            ArohiJson.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw ToolException("The page gave back something unreadable: ${e.message}")
        }
        (result as? JsonObject)?.string("script_error")?.let { throw ToolException("The script failed in the page: $it") }
        return result
    }

    return listOf(
        AgentTool(
            name = "display_open",
            description = "Show something in the floating display window over other apps, as a new tab or in place of an old " +
                "one. kind 'canvas': 'content' is HTML (a full page or a fragment) that you write; it runs in a closed box " +
                "with no network at all, and only these bundled libraries can be loaded: /lib/chart.umd.min.js (Chart.js), " +
                "/lib/mermaid.min.js (Mermaid), /lib/sql-wasm.js with /lib/sql-wasm.wasm (sql.js), and in a module script " +
                "import 'three' and 'three/addons/controls/OrbitControls.js'. kind 'browser': 'content' is an http(s) " +
                "address, loaded from the real network. kind 'text': 'content' is plain text. kind 'image': 'content' is " +
                "the path of a picture file on the phone. The result is measured by the window itself: 'loaded', " +
                "'script_errors' (errors the page wrote while it ran) and 'screen'. At most $MAX_DISPLAY_TABS tabs.",
            parameters = schema(
                "kind" to str("What to show", DisplayKind.entries.map { it.label }),
                "title" to str("A short title for the tab"),
                "content" to str("HTML, address, text or file path, by kind"),
                "replace_tab" to int("Id of a tab whose content this replaces. Left out: a new tab"),
                required = listOf("kind", "title", "content"),
            ),
            owner = DISPLAY_TOOLS_OWNER,
            labelKeys = listOf("kind", "title"),
        ) { args ->
            mustHaveControl()
            if (!canDraw()) throw ToolException("Android has not given the app the right to draw over other apps, so the display cannot be shown")
            val kind = DisplayKind.entries.firstOrNull { it.label == args.need("kind") } ?: throw ToolException("Unknown kind")
            val content = args.need("content")
            if (content.isBlank()) throw ToolException("The content is empty")
            if (content.length > MAX_SOURCE_CHARS) throw ToolException("The content is longer than $MAX_SOURCE_CHARS characters")
            if (kind == DisplayKind.BROWSER && !content.startsWith("http://") && !content.startsWith("https://")) {
                throw ToolException("A browser tab needs an address that starts with http:// or https://")
            }
            val tab = try {
                workspace.open(kind, args.need("title").take(60), content, args.integer("replace_tab"))
            } catch (e: WorkspaceException) {
                throw ToolException(e.message ?: "The tab could not be opened")
            }
            fun reportNow(): TabReport? = workspace.reports.value[tab.id]?.takeIf { it.version == tab.version }
            val ended = withTimeoutOrNull(LOAD_WAIT_MILLIS) {
                workspace.reports.first { reportNow()?.let { it.loaded || it.failure != null } == true }
            } != null
            // Scripts of a page go on after it has loaded; their first errors are given a moment to arrive.
            if (ended && kind.isPage) delay(SCRIPT_SETTLE_MILLIS)
            val report = reportNow()
            report?.failure?.let { throw ToolException("Tab ${tab.id} was opened but its content did not load: $it") }
            val screen = awaitScreen { it.attached }
            val facts: JsonObjectBuilder.() -> Unit = {
                put("tab", tab.id)
                put("loaded", report?.loaded == true)
                put("screen", screen.mode.label)
                if (report != null && report.pageTitle.isNotEmpty()) put("page_title", report.pageTitle)
                if (report != null && report.scriptErrors.isNotEmpty()) putJsonArray("script_errors") { report.scriptErrors.forEach { add(JsonPrimitive(it)) } }
            }
            when {
                report?.loaded != true -> ok {
                    facts()
                    put("waited_seconds", LOAD_WAIT_MILLIS / 1000)
                }
                !screen.attached -> throw ToolException("The content loaded, but the display window is not on the screen")
                report?.scriptErrors.orEmpty().isNotEmpty() -> ok { facts() }
                else -> checked(true, "the window is on the screen and the content reported that it finished loading", facts)
            }
        },
        AgentTool(
            name = "display_manage",
            description = "Change the floating display window. Actions: select (bring tab to the front), close_tab, close_all, " +
                "show_again (reopen the tabs closed last, also those kept from before the app was restarted), minimize, " +
                "maximize, restore (normal window), move (place and size in percent of the screen), give_control (the user " +
                "takes over the display: from then on the app refuses every change you try to make to it), take_control " +
                "(asks the user on the screen for the display back; it is yours again only when they allow it).",
            parameters = schema(
                "action" to str(
                    "What to do",
                    listOf("select", "close_tab", "close_all", "show_again", "minimize", "maximize", "restore", "move", "give_control", "take_control"),
                ),
                "tab" to int("Tab id, for select and close_tab"),
                "x" to int("Left edge in percent of the screen width, for move"),
                "y" to int("Top edge in percent of the screen height, for move"),
                "width" to int("Width in percent of the screen width, for move"),
                "height" to int("Height in percent of the screen height, for move"),
                required = listOf("action"),
            ),
            owner = DISPLAY_TOOLS_OWNER,
            labelKeys = listOf("action"),
        ) { args ->
            val action = args.need("action")
            if (action == "give_control") {
                workspace.setUserControl(true)
                return@AgentTool checked(workspace.state.value.userControl, "the display is marked as under the user's control")
            }
            if (action == "take_control") {
                if (!workspace.state.value.userControl) return@AgentTool ok { put("already_yours", true) }
                workspace.setMinimized(false)
                workspace.setUserControl(false)
                return@AgentTool checked(!workspace.state.value.userControl, "the display is no longer marked as under the user's control")
            }
            mustHaveControl()
            try {
                when (action) {
                    "select" -> {
                        val id = tabOf(args).id
                        workspace.select(id)
                        checked(workspace.state.value.selected == id, "tab $id is the one in front")
                    }
                    "close_tab" -> {
                        val id = tabOf(args).id
                        workspace.closeTab(id)
                        checked(workspace.state.value.tabs.none { it.id == id }, "tab $id is no longer in the display") {
                            put("tabs_left", workspace.state.value.tabs.size)
                        }
                    }
                    "close_all" -> {
                        workspace.closeAll()
                        checked(awaitScreen { it.mode == ScreenMode.HIDDEN }.mode == ScreenMode.HIDDEN, "the window is off the screen")
                    }
                    "show_again" -> {
                        val back = workspace.showAgain()
                        if (back == 0) throw ToolException("There is nothing to show again, or the display is full")
                        checked(awaitScreen { it.attached }.attached, "the window is on the screen again") { put("tabs_back", back) }
                    }
                    "minimize" -> {
                        if (!workspace.state.value.open) throw ToolException("The display is not open")
                        workspace.setMinimized(true)
                        val minimized = setOf(ScreenMode.ICON, ScreenMode.BAR)
                        val mode = awaitScreen { it.mode in minimized }.mode
                        checked(mode in minimized, "the window reports it is minimized") { put("screen", mode.label) }
                    }
                    "maximize", "restore", "move" -> {
                        if (!workspace.state.value.open) throw ToolException("The display is not open")
                        val wanted = if (action == "maximize") ScreenMode.MAXIMIZED else ScreenMode.WINDOW
                        when (action) {
                            "maximize" -> workspace.setMaximized(true)
                            "restore" -> workspace.setMaximized(false)
                            else -> {
                                val old = workspace.state.value.frame
                                workspace.setMinimized(false)
                                workspace.setFrame(
                                    Frame(
                                        args.integer("x")?.div(100f) ?: old.x,
                                        args.integer("y")?.div(100f) ?: old.y,
                                        args.integer("width")?.div(100f) ?: old.width,
                                        args.integer("height")?.div(100f) ?: old.height,
                                    ),
                                )
                            }
                        }
                        // The window is measured a moment later, after Android has laid it out again.
                        delay(SCRIPT_SETTLE_MILLIS)
                        val screen = awaitScreen { it.mode == wanted }
                        checked(screen.mode == wanted, "the window reports it is shown as ${wanted.label}") { putFrame(screen.frame) }
                    }
                    else -> throw ToolException("Unknown action '$action'")
                }
            } catch (e: WorkspaceException) {
                throw ToolException(e.message ?: "The display could not be changed")
            }
        },
        AgentTool(
            name = "display_read",
            description = "Read what the floating display really shows now: every tab with what the window measured about " +
                "it (loaded, failure, script errors, address), where the window is on the screen, whether the user has " +
                "taken it over, and the visible text of one tab (the front one unless 'tab' is given).",
            parameters = schema("tab" to int("Tab id whose text is read. Left out: the tab in front")),
            owner = DISPLAY_TOOLS_OWNER,
            readOnly = true,
            recorded = false,
        ) { args ->
            val state = workspace.state.value
            val reports = workspace.reports.value
            val screen = workspace.screen.value
            val tab = if (state.open) tabOf(args) else null
            val text = when {
                tab == null -> null
                tab.kind == DisplayKind.TEXT -> tab.source
                tab.kind.isPage -> (runIn(tab, "return document.body?document.body.innerText:''") as? JsonPrimitive)?.content.orEmpty()
                else -> null
            }
            ok {
                put("open", state.open)
                put("screen", screen.mode.label)
                put("on_screen", screen.attached)
                putFrame(screen.frame)
                put("user_has_control", state.userControl)
                put("tabs_closed_last", state.closed.size)
                putJsonArray("tabs") {
                    state.tabs.forEach { each ->
                        val report = reports[each.id]?.takeIf { it.version == each.version }
                        add(
                            buildJsonObject {
                                put("tab", each.id)
                                put("kind", each.kind.label)
                                put("title", each.title)
                                put("in_front", each.id == state.selected)
                                put("loaded", report?.loaded == true)
                                report?.failure?.let { put("failure", it) }
                                if (report != null && report.url.isNotEmpty() && each.kind == DisplayKind.BROWSER) put("address", report.url)
                                if (report != null && report.scriptErrors.isNotEmpty()) {
                                    putJsonArray("script_errors") { report.scriptErrors.forEach { add(JsonPrimitive(it)) } }
                                }
                            },
                        )
                    }
                }
                if (tab != null && text != null) {
                    put("text_of_tab", tab.id)
                    put("text", text.take(MAX_TEXT_CHARS))
                    if (text.length > MAX_TEXT_CHARS) put("text_cut", true)
                }
            }
        },
        AgentTool(
            name = "display_act",
            description = "Do something inside a canvas or browser tab of the floating display. click: click the element " +
                "matching the CSS 'selector'; the result says only that the element was found and clicked, what the click " +
                "caused has to be read afterwards. type: put 'text' into the input matching 'selector'; the value is read " +
                "back. scroll: scroll down by 'amount' pixels (negative: up); the positions before and after are given. " +
                "script: run JavaScript 'code' in the page; 'result' is the value of its last expression.",
            parameters = schema(
                "action" to str("What to do", listOf("click", "type", "scroll", "script")),
                "tab" to int("Tab id. Left out: the tab in front"),
                "selector" to str("CSS selector, for click and type"),
                "text" to str("Text to put in, for type"),
                "amount" to int("Pixels, for scroll"),
                "code" to str("JavaScript, for script"),
                required = listOf("action"),
            ),
            owner = DISPLAY_TOOLS_OWNER,
            labelKeys = listOf("action", "selector"),
        ) { args ->
            mustHaveControl()
            val tab = tabOf(args)
            val action = args.need("action")
            // The user may have taken over while this call was in flight.
            mustHaveControl()
            fun quoted(key: String) = JsonPrimitive(args.need(key)).toString()
            val find = "var e=document.querySelector(${if (action == "click" || action == "type") quoted("selector") else "null"});" +
                "if(!e)return {found:false};"
            when (action) {
                "click" -> {
                    val result = runIn(
                        tab,
                        find + "e.scrollIntoView({block:'center'});e.click();" +
                            "return {found:true,tag:e.tagName,label:(e.innerText||e.value||'').slice(0,80)}",
                    ) as JsonObject
                    if (result.boolean("found") != true) throw ToolException("No element in the page matches the selector")
                    ok {
                        put("clicked_tag", result.string("tag").orEmpty())
                        put("clicked_label", result.string("label").orEmpty())
                    }
                }
                "type" -> {
                    val text = args.need("text")
                    val result = runIn(
                        tab,
                        find + "e.focus();e.value=${quoted("text")};" +
                            "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));" +
                            "return {found:true,value:String(e.value)}",
                    ) as JsonObject
                    if (result.boolean("found") != true) throw ToolException("No element in the page matches the selector")
                    checked(result.string("value") == text, "the input's value was read back and compared with the text") {
                        put("value_now", result.string("value").orEmpty())
                    }
                }
                "scroll" -> {
                    val amount = args.integer("amount") ?: throw ToolException("Missing 'amount'")
                    val result = runIn(tab, "var b=window.scrollY;window.scrollBy(0,$amount);return {before:b,after:window.scrollY}") as JsonObject
                    val before = result.integer("before")
                    val after = result.integer("after")
                    val facts: JsonObjectBuilder.() -> Unit = {
                        put("position_before", before)
                        put("position_after", after)
                    }
                    if (before != after) checked(true, "the page's scroll position changed", facts) else ok(facts)
                }
                "script" -> {
                    val result = runIn(tab, "var r=(0,eval)(${quoted("code")});return r===undefined?null:r")
                    ok { put("result", result) }
                }
                else -> throw ToolException("Unknown action '$action'")
            }
        },
    )
}

private fun JsonObjectBuilder.putFrame(frame: Frame?) {
    if (frame == null) return
    putJsonObject("window") {
        put("x", (frame.x * 100).toInt())
        put("y", (frame.y * 100).toInt())
        put("width", (frame.width * 100).toInt())
        put("height", (frame.height * 100).toInt())
    }
}
