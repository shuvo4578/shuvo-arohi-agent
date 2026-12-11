package dev.arohi.agent.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

const val MAX_DISPLAY_TABS = 6

/** The made-up host canvas pages live on. Nothing outside the app answers for it. */
const val CANVAS_HOST = "canvas.arohi.invalid"

/** Tells the page where the bundled libraries are, so `import ... from 'three'` works offline. */
private const val CANVAS_HEAD = """<meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">""" +
    """<script type="importmap">{"imports":{"three":"/lib/three.module.js",""" +
    """"three/addons/controls/OrbitControls.js":"/lib/OrbitControls.js"}}</script>"""

private val HeadTag = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
private val HtmlTag = Regex("<html[^>]*>", RegexOption.IGNORE_CASE)

/** The agent's canvas code as a whole page: a full document gets the library map added, a piece is wrapped. */
fun canvasPage(source: String): String {
    val head = HeadTag.find(source)
    if (head != null) return source.replaceRange(head.range, head.value + CANVAS_HEAD)
    val html = HtmlTag.find(source)
    if (html != null) return source.replaceRange(html.range, html.value + "<head>$CANVAS_HEAD</head>")
    return "<!doctype html><html><head>$CANVAS_HEAD<style>html,body{margin:0;height:100%;background:#0b1020;color:#e6f1ff;" +
        "font-family:sans-serif}</style></head><body>$source</body></html>"
}

/** What a tab of the display window shows. */
@Serializable
enum class DisplayKind(val label: String) {
    /** A page written by the agent, run in the closed box. */
    CANVAS("canvas"),

    /** A live web page. */
    BROWSER("browser"),

    /** Plain text: code, command output, notes. */
    TEXT("text"),

    /** A picture from a file on the phone. */
    IMAGE("image"),
    ;

    /** True when the tab is a web page the window can read and act on. */
    val isPage: Boolean get() = this == CANVAS || this == BROWSER
}

/**
 * One tab. [source] is the page for a canvas, the address for a browser, the text itself for text
 * and the file path for an image. [version] goes up each time the content is replaced.
 */
@Serializable
data class DisplayTab(val id: Int, val kind: DisplayKind, val title: String, val source: String, val version: Int = 0)

/** A place and size on the screen, each value a share of the screen from 0 to 1. */
data class Frame(val x: Float, val y: Float, val width: Float, val height: Float) {
    /** The same frame made to fit on the screen and to stay large enough to use. */
    fun fitted(): Frame {
        val w = width.coerceIn(MIN_WIDTH, 1f)
        val h = height.coerceIn(MIN_HEIGHT, 1f)
        return Frame(x.coerceIn(0f, 1f - w), y.coerceIn(0f, 1f - h), w, h)
    }

    companion object {
        const val MIN_WIDTH = 0.4f
        const val MIN_HEIGHT = 0.2f
        val Default = Frame(0.04f, 0.12f, 0.92f, 0.5f)
    }
}

data class WorkspaceState(
    val tabs: List<DisplayTab> = emptyList(),
    val selected: Int? = null,
    val minimized: Boolean = false,
    val maximized: Boolean = false,
    /** True while the user has taken over: the agent may then change nothing in the window. */
    val userControl: Boolean = false,
    val frame: Frame = Frame.Default,
    /** The tabs closed last, kept so they can be shown again. */
    val closed: List<DisplayTab> = emptyList(),
) {
    val open: Boolean get() = tabs.isNotEmpty()
    val current: DisplayTab? get() = tabs.firstOrNull { it.id == selected }
}

/** What the window itself saw about one tab's content. Written only by the window. */
data class TabReport(
    val version: Int,
    val loaded: Boolean = false,
    val failure: String? = null,
    val scriptErrors: List<String> = emptyList(),
    val pageTitle: String = "",
    val url: String = "",
)

/** What is really on the screen, measured from the window's own view. Written only by the window. */
data class ScreenFacts(val attached: Boolean = false, val mode: ScreenMode = ScreenMode.HIDDEN, val frame: Frame? = null)

/** How the display is on the screen right now. */
enum class ScreenMode(val label: String) {
    HIDDEN("hidden"),
    WINDOW("window"),
    MAXIMIZED("maximized"),

    /** Minimized while the floating icon is on: nothing is drawn and a tap on the icon brings it back. */
    ICON("minimized_to_icon"),

    /** Minimized while the floating icon is off: only the title bar is drawn. */
    BAR("minimized_to_bar"),
}

/** A change to the display that cannot be made; the message is safe to tell the agent. */
class WorkspaceException(message: String) : Exception(message)

/**
 * The display window's state: its tabs and where it is. It only holds what is wanted; the window
 * draws it and reports back what really happened in [reports] and [screen].
 */
class Workspace {
    private val _state = MutableStateFlow(WorkspaceState())
    val state: StateFlow<WorkspaceState> = _state

    val reports = MutableStateFlow<Map<Int, TabReport>>(emptyMap())
    val screen = MutableStateFlow(ScreenFacts())

    /**
     * Set by the window: runs a script in a tab's page and gives back its result as JSON text, or
     * null when the tab has no page on the screen.
     */
    @Volatile
    var evaluate: (suspend (Int, String) -> String?)? = null

    private var nextId = 1

    /** Opens a new tab, or replaces the content of tab [replace], and brings it to the front. */
    @Synchronized
    fun open(kind: DisplayKind, title: String, source: String, replace: Int? = null): DisplayTab {
        val now = _state.value
        val tab = if (replace != null) {
            val old = now.tabs.firstOrNull { it.id == replace } ?: throw WorkspaceException("The display has no tab $replace")
            old.copy(kind = kind, title = title, source = source, version = old.version + 1)
        } else {
            if (now.tabs.size >= MAX_DISPLAY_TABS) {
                throw WorkspaceException("The display already has $MAX_DISPLAY_TABS tabs; one has to be closed or replaced first")
            }
            DisplayTab(nextId++, kind, title, source)
        }
        reports.update { it - tab.id }
        _state.value = now.copy(
            tabs = if (replace != null) now.tabs.map { if (it.id == tab.id) tab else it } else now.tabs + tab,
            selected = tab.id,
            minimized = false,
        )
        return tab
    }

    @Synchronized
    fun select(id: Int) {
        val now = _state.value
        if (now.tabs.none { it.id == id }) throw WorkspaceException("The display has no tab $id")
        _state.value = now.copy(selected = id)
    }

    @Synchronized
    fun closeTab(id: Int) {
        val now = _state.value
        val tab = now.tabs.firstOrNull { it.id == id } ?: throw WorkspaceException("The display has no tab $id")
        val left = now.tabs - tab
        reports.update { it - id }
        _state.value = now.copy(
            tabs = left,
            selected = if (now.selected == id) left.lastOrNull()?.id else now.selected,
            closed = listOf(tab),
            minimized = now.minimized && left.isNotEmpty(),
        )
    }

    @Synchronized
    fun closeAll() {
        val now = _state.value
        if (!now.open) return
        reports.value = emptyMap()
        _state.value = now.copy(tabs = emptyList(), selected = null, closed = now.tabs, minimized = false)
    }

    /** Opens the tabs closed last again. Returns how many came back. */
    @Synchronized
    fun showAgain(): Int {
        val now = _state.value
        val back = now.closed.take(MAX_DISPLAY_TABS - now.tabs.size).map { it.copy(id = nextId++, version = 0) }
        if (back.isEmpty()) return 0
        _state.value = now.copy(tabs = now.tabs + back, selected = back.last().id, closed = emptyList(), minimized = false)
        return back.size
    }

    /** The tabs worth keeping for a later start of the app: the open ones, or else the ones closed last. */
    fun remembered(): List<DisplayTab> = _state.value.let { it.tabs.ifEmpty { it.closed } }

    /** Puts tabs kept from an earlier run where [showAgain] finds them. Does nothing once something is open or closed. */
    fun restore(kept: List<DisplayTab>) = _state.update {
        if (it.open || it.closed.isNotEmpty()) it else it.copy(closed = kept.take(MAX_DISPLAY_TABS))
    }

    fun setMinimized(on: Boolean) = _state.update { if (it.open) it.copy(minimized = on) else it }

    fun setMaximized(on: Boolean) = _state.update { it.copy(maximized = on, minimized = false) }

    fun setFrame(frame: Frame) = _state.update { it.copy(frame = frame.fitted(), maximized = false) }

    fun setUserControl(on: Boolean) = _state.update { it.copy(userControl = on) }

    /** Lets the window change its report for the tab content it loaded as [version]; older loads are ignored. */
    fun report(id: Int, version: Int, change: (TabReport) -> TabReport) = reports.update { all ->
        val old = all[id]?.takeIf { it.version == version } ?: return@update all
        all + (id to change(old))
    }

    /** Starts a fresh report for content the window begins to load. */
    fun beginReport(id: Int, version: Int) = reports.update { it + (id to TabReport(version)) }
}
