package com.igris.gbaemu

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Playable shell for the mGBA core — v2.
 *
 * Threading (unchanged from v1): a single emulation thread owns the
 * core. Every native call that touches the core (load, reset, states,
 * cheats, memory scans, frame step, audio drain) runs on that thread —
 * UI actions are posted as lambdas into [commands] and drained between
 * frames. Input is the exception by design: touch/gamepad handlers only
 * update bitmask ints on the UI thread; the emulation thread reads the
 * combined mask via [keyMask] and applies it with nativeSetKeys.
 *
 * v2 additions: fast-forward, hide-controls toggle, "Connect to Igris"
 * channel client (update check + command fetch), ROM finder
 * (MediaStore + optional all-files scan), cheat modifier UI over the
 * bridge's memory search/freeze, and a debug recorder (rolling last
 * ~5 s of frame data + app log ring, one-tap bundle save).
 */
class MainActivity : Activity() {

    companion object {
        // v5: there is deliberately NO built-in channel URL. The channel
        // belongs to whoever owns the app — see channelBase() / Agent setup.
        private const val REQ_PICK_ROM = 1001
        private const val GBA_W = 240
        private const val GBA_H = 160
        private const val AUDIO_MAX_FRAMES = 4096
        private const val SCAN_LIST_CAP = 200
        private const val RECORDER_CAP = 300 // ~5 s at 60 fps
        private const val LOG_CAP = 200

        // GBA key bitmask: bit n = 1 shl GBA_KEY_n (mgba/internal/gba/input.h)
        private const val KEY_A = 1 shl 0
        private const val KEY_B = 1 shl 1
        private const val KEY_SELECT = 1 shl 2
        private const val KEY_START = 1 shl 3
        private const val KEY_RIGHT = 1 shl 4
        private const val KEY_LEFT = 1 shl 5
        private const val KEY_UP = 1 shl 6
        private const val KEY_DOWN = 1 shl 7
        private const val KEY_R = 1 shl 8
        private const val KEY_L = 1 shl 9

        // Owner-agnostic Agent setup text (v5). Generic on purpose: any
        // app owner, any AI agent, any public file host. No names and no
        // specific repository — the channel belongs to the owner.
        const val AGENT_SETUP_TEXT = """
This app can receive updates and live commands from your own AI agent, through a channel that you own. It ships with no built-in channel and needs no account on this phone: you point the app at a folder of files on the public web, and your agent publishes to that folder.

WHAT THE APP POLLS

Once a channel base URL is set (Connect, then Edit URL), the app fetches two files from that folder:

1) manifest.json — update offers:
{
  "latestVersionCode": 6,
  "apkUrl": "https://example.org/path/app.apk",
  "sha256": "<SHA-256 of the APK, hex>",
  "notes": "what changed"
}

2) commands.json — a JSON array of command objects:
[
  { "id": "c1", "type": "apply_cheat",
    "payload": { "code": "82005274 0A84" } },
  { "id": "c2", "type": "set_fast_forward",
    "payload": { "enabled": true, "speed": 2 } },
  { "id": "c3", "type": "deliver_rom",
    "payload": { "name": "game.gba",
      "url": "https://example.org/path/game.gba",
      "sha256": "<SHA-256 of the ROM file, hex>" } }
]

COMMANDS

Every command has a unique "id" and a "type". Each id is applied at most once — the app remembers applied ids, so republishing the same file is safe. Unknown types are ignored.

• apply_cheat — payload.code: a GameShark / CodeBreaker / Action Replay code string
• clear_cheats — removes all active cheats (no payload)
• save_state — saves a state into the app's state slot
• load_state — loads that state (skipped if none exists)
• set_fast_forward — payload.enabled (true/false) and payload.speed (for example 2 or 4)
• deliver_rom — payload.name, payload.url and payload.sha256: downloads a ROM file into this app's ROM library. The checksum is mandatory — a missing or mismatched sha256 is refused. The name must be a plain file name (no folders) ending in .gba, .agb, .bin or .zip, and downloads are capped at 64 MB. The ROM is only added to the library; it never interrupts a running game.

UPDATE SAFETY

An update is offered only when latestVersionCode is higher than the installed build. The app downloads the APK, computes its SHA-256, and refuses the update unless it matches the manifest's "sha256" exactly — a manifest with no checksum is refused outright. The verified APK is handed to the system installer, which also checks that it is signed with the same key as the installed app. Nothing ever installs silently.

SET IT UP WITH YOUR AGENT

1. Create a public repository (for example on GitHub), or any public static web folder. Reading it must require no login.
2. Publish manifest.json and commands.json in that folder, in the formats above. The full specification is the PROTOCOL.md in the channel template — your agent can work from that document, or from the formats on this screen.
3. Paste the folder's raw base URL into this app's channel URL setting (Connect, then Edit URL). The app appends "manifest.json" and "commands.json" to it.
4. Your agent publishes new builds and commands to the same folder, using a token scoped to that repository only. Keep the token with your agent — the phone never needs any credential.

One caution: anyone who can write to your channel folder can send commands to this app. Keep write access limited to your own agent.
"""
    }

    private val prefs by lazy { getSharedPreferences("gbaemu", MODE_PRIVATE) }

    private lateinit var imageView: ImageView
    private lateinit var statusText: TextView
    private lateinit var emptyText: TextView
    private lateinit var controlsLayer: FrameLayout
    private lateinit var ffButton: Button
    private lateinit var hideButton: Button
    private lateinit var topContainer: LinearLayout
    private lateinit var showUiButton: Button

    // ---- emulation thread state ----
    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    @Volatile private var emuRunning = false
    private var emuThread: Thread? = null
    private val rawPixels = IntArray(GBA_W * GBA_H)
    private val argbPixels = IntArray(GBA_W * GBA_H)
    private val frameBitmap: Bitmap = Bitmap.createBitmap(GBA_W, GBA_H, Bitmap.Config.ARGB_8888)
    private var audioTrack: AudioTrack? = null
    private val audioBuffer: ByteBuffer = ByteBuffer.allocateDirect(AUDIO_MAX_FRAMES * 4)
    private val audioScratch = ByteArray(AUDIO_MAX_FRAMES * 4)
    @Volatile private var currentRomPath: String? = null

    // ---- input state (UI thread writes, emu thread reads via keyMask) ----
    private var touchMask = 0
    private var padButtonMask = 0
    private var padAxisMask = 0
    private val keyMask = AtomicInteger(0)

    // ---- v2 state ----
    /** Frame multiplier: 1 = normal, 2 or 4 = fast-forward. */
    @Volatile private var ffSpeed = 1
    @Volatile private var controlsHidden = false

    // Debug recorder rings (synchronized on themselves).
    private val recorderRing = java.util.ArrayDeque<String>()
    private val logRing = java.util.ArrayDeque<String>()

    private fun refreshKeys() {
        keyMask.set(touchMask or padButtonMask or padAxisMask)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun dbgLog(msg: String) {
        val line = "${System.currentTimeMillis()} $msg"
        synchronized(logRing) {
            logRing.addLast(line)
            while (logRing.size > LOG_CAP) logRing.removeFirst()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controlsHidden = prefs.getBoolean("hideControls", false)
        buildUi()
        applyControlsVisibility()
        startEmu()
        dbgLog("app created; bridge ${runCatching { NativeCore.nativeVersion() }.getOrDefault("?")}")
    }

    override fun onDestroy() {
        emuRunning = false
        try {
            emuThread?.join(3000)
        } catch (e: InterruptedException) {
            // shutting down anyway
        }
        emuThread = null
        super.onDestroy()
    }

    // ================= UI construction (framework widgets only) =================

    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(0xFF000000.toInt())

        imageView = ImageView(this)
        imageView.scaleType = ImageView.ScaleType.FIT_CENTER
        root.addView(
            imageView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        emptyText = TextView(this)
        emptyText.text = "No ROM loaded\n\nTap OPEN ROM and pick a .gba file,\nor use FIND ROMS to scan this phone.\nNo ROMs are bundled with this app."
        emptyText.setTextColor(0xFFCCCCCC.toInt())
        emptyText.textSize = 16f
        emptyText.gravity = Gravity.CENTER
        root.addView(
            emptyText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // ---- top container: v1 bar + v2 bar ----
        topContainer = LinearLayout(this)
        topContainer.orientation = LinearLayout.VERTICAL

        val topBar = LinearLayout(this)
        topBar.orientation = LinearLayout.HORIZONTAL
        topBar.setBackgroundColor(0x99000000.toInt())
        topBar.setPadding(dp(6), dp(4), dp(6), dp(4))
        topBar.addView(menuButton("Open ROM") { pickRom() })
        topBar.addView(menuButton("Save") { onSaveState() })
        topBar.addView(menuButton("Load") { onLoadState() })
        topBar.addView(menuButton("Reset") {
            postCommand { NativeCore.nativeReset() }
        })
        topBar.addView(menuButton("Cheat") { showCheatDialog() })
        statusText = TextView(this)
        statusText.setTextColor(0xFFFFFFFF.toInt())
        statusText.textSize = 14f
        statusText.gravity = Gravity.CENTER_VERTICAL
        statusText.text = "Igris GBA"
        topBar.addView(
            statusText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        )
        topContainer.addView(topBar)

        val v2Bar = LinearLayout(this)
        v2Bar.orientation = LinearLayout.HORIZONTAL
        v2Bar.setBackgroundColor(0x66000000.toInt())
        v2Bar.setPadding(dp(6), dp(2), dp(6), dp(2))
        ffButton = menuButton("FF: Off") { cycleFastForward() }
        v2Bar.addView(ffButton)
        v2Bar.addView(menuButton("Connect") { onConnect() })
        v2Bar.addView(menuButton("Find ROMs") { onFindRoms() })
        v2Bar.addView(menuButton("Modifier") { showCheatModifier() })
        v2Bar.addView(menuButton("Debug") { onDebugCapture() })
        hideButton = menuButton("Hide UI") { toggleControls() }
        v2Bar.addView(hideButton)
        topContainer.addView(v2Bar)

        root.addView(
            topContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        // ---- touch controls layer (hideable) ----
        controlsLayer = FrameLayout(this)
        root.addView(
            controlsLayer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // ---- shoulder buttons ----
        val lBtn = padButton("L", 20f)
        bindTouch(lBtn, KEY_L)
        val lParams = FrameLayout.LayoutParams(dp(64), dp(40), Gravity.TOP or Gravity.LEFT)
        lParams.topMargin = dp(84)
        lParams.leftMargin = dp(10)
        controlsLayer.addView(lBtn, lParams)

        val rBtn = padButton("R", 20f)
        bindTouch(rBtn, KEY_R)
        val rParams = FrameLayout.LayoutParams(dp(64), dp(40), Gravity.TOP or Gravity.RIGHT)
        rParams.topMargin = dp(84)
        rParams.rightMargin = dp(10)
        controlsLayer.addView(rBtn, rParams)

        // ---- D-pad cluster (bottom-left) ----
        val dpad = RelativeLayout(this)
        val upBtn = padButton("▲", 16f)
        val upParams = RelativeLayout.LayoutParams(dp(54), dp(54))
        upParams.addRule(RelativeLayout.ALIGN_PARENT_TOP)
        upParams.addRule(RelativeLayout.CENTER_HORIZONTAL)
        dpad.addView(upBtn, upParams)
        bindTouch(upBtn, KEY_UP)

        val downBtn = padButton("▼", 16f)
        val downParams = RelativeLayout.LayoutParams(dp(54), dp(54))
        downParams.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        downParams.addRule(RelativeLayout.CENTER_HORIZONTAL)
        dpad.addView(downBtn, downParams)
        bindTouch(downBtn, KEY_DOWN)

        val leftBtn = padButton("◀", 16f)
        val leftParams = RelativeLayout.LayoutParams(dp(54), dp(54))
        leftParams.addRule(RelativeLayout.ALIGN_PARENT_LEFT)
        leftParams.addRule(RelativeLayout.CENTER_VERTICAL)
        dpad.addView(leftBtn, leftParams)
        bindTouch(leftBtn, KEY_LEFT)

        val rightBtn = padButton("▶", 16f)
        val rightParams = RelativeLayout.LayoutParams(dp(54), dp(54))
        rightParams.addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
        rightParams.addRule(RelativeLayout.CENTER_VERTICAL)
        dpad.addView(rightBtn, rightParams)
        bindTouch(rightBtn, KEY_RIGHT)

        val dpadParams = FrameLayout.LayoutParams(dp(162), dp(162), Gravity.BOTTOM or Gravity.LEFT)
        dpadParams.leftMargin = dp(14)
        dpadParams.bottomMargin = dp(14)
        controlsLayer.addView(dpad, dpadParams)

        // ---- A/B cluster (bottom-right) ----
        val ab = LinearLayout(this)
        ab.orientation = LinearLayout.HORIZONTAL
        val bBtn = padButton("B", 20f)
        val bParams = LinearLayout.LayoutParams(dp(62), dp(62))
        bParams.topMargin = dp(22)
        ab.addView(bBtn, bParams)
        bindTouch(bBtn, KEY_B)
        val aBtn = padButton("A", 20f)
        val aParams = LinearLayout.LayoutParams(dp(62), dp(62))
        aParams.leftMargin = dp(12)
        ab.addView(aBtn, aParams)
        bindTouch(aBtn, KEY_A)
        val abParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.RIGHT
        )
        abParams.rightMargin = dp(16)
        abParams.bottomMargin = dp(20)
        controlsLayer.addView(ab, abParams)

        // ---- Start/Select (bottom-center) ----
        val ss = LinearLayout(this)
        ss.orientation = LinearLayout.HORIZONTAL
        val selBtn = padButton("Select", 11f)
        ss.addView(selBtn, LinearLayout.LayoutParams(dp(58), dp(30)))
        bindTouch(selBtn, KEY_SELECT)
        val startBtn = padButton("Start", 11f)
        val startParams = LinearLayout.LayoutParams(dp(58), dp(30))
        startParams.leftMargin = dp(10)
        ss.addView(startBtn, startParams)
        bindTouch(startBtn, KEY_START)
        val ssParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        ssParams.bottomMargin = dp(10)
        controlsLayer.addView(ss, ssParams)

        // ---- floating restore button (v4) ----
        // Visible ONLY while the UI is hidden: hiding now takes the top
        // bars (and the Hide UI button itself) away too, so touch users
        // need a way back. Backbone users can also use L2.
        showUiButton = Button(this)
        showUiButton.text = "UI"
        showUiButton.textSize = 12f
        showUiButton.minWidth = 0
        showUiButton.minHeight = 0
        showUiButton.alpha = 0.55f
        showUiButton.isFocusable = false
        showUiButton.setOnClickListener { toggleControls() }
        val showParams = FrameLayout.LayoutParams(
            dp(40), dp(40), Gravity.BOTTOM or Gravity.END
        )
        showParams.bottomMargin = dp(10)
        showParams.marginEnd = dp(10)
        root.addView(showUiButton, showParams)

        // ---- v7: respect the system bars automatically ----
        // The restore button (and, in landscape, the touch controls)
        // used to sit tight against — or under — the navigation bar,
        // and the owner had to hide/minimize the bar by hand. Instead,
        // listen for the window insets (navigation bar, status bar,
        // display cutout) and keep both inside the safe area, in both
        // orientations, wherever Android puts the bars.
        root.setOnApplyWindowInsetsListener { _, insets ->
            val (insL, insT, insR, insB) = safeInsets(insets)
            // Touch controls: pad the layer itself, so every control
            // (D-pad, A/B, L/R, Start/Select) lays out inside the safe
            // area. Their relative layout is unchanged.
            controlsLayer.setPadding(insL, insT, insR, insB)
            // Restore button: keep its 10dp design margin and add the
            // bottom/end insets on top, so it is always fully visible
            // and tappable without touching any system bar.
            val lp = showUiButton.layoutParams as FrameLayout.LayoutParams
            val endInset =
                if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) insL else insR
            lp.bottomMargin = dp(10) + insB
            lp.marginEnd = dp(10) + endInset
            showUiButton.layoutParams = lp
            insets
        }

        setContentView(root)
        root.requestApplyInsets()
    }

    /** System-bar + display-cutout insets as [left, top, right, bottom]. */
    private fun safeInsets(insets: WindowInsets): IntArray {
        return if (Build.VERSION.SDK_INT >= 30) {
            val ins = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            intArrayOf(ins.left, ins.top, ins.right, ins.bottom)
        } else {
            var l = insets.systemWindowInsetLeft
            var t = insets.systemWindowInsetTop
            var r = insets.systemWindowInsetRight
            var b = insets.systemWindowInsetBottom
            if (Build.VERSION.SDK_INT >= 28) {
                insets.displayCutout?.let { cut ->
                    l = maxOf(l, cut.safeInsetLeft)
                    t = maxOf(t, cut.safeInsetTop)
                    r = maxOf(r, cut.safeInsetRight)
                    b = maxOf(b, cut.safeInsetBottom)
                }
            }
            intArrayOf(l, t, r, b)
        }
    }

    private fun menuButton(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 12f
        b.minWidth = 0
        b.minHeight = 0
        b.isFocusable = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun padButton(label: String, textSize: Float): Button {
        val b = Button(this)
        b.text = label
        b.textSize = textSize
        b.minWidth = 0
        b.minHeight = 0
        b.setPadding(0, 0, 0, 0)
        // Not focusable: gamepad keys must keep flowing to the Activity.
        b.isFocusable = false
        b.alpha = 0.75f
        return b
    }

    private fun bindTouch(v: View, bit: Int) {
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchMask = touchMask or bit
                    view.isPressed = true
                    refreshKeys()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touchMask = touchMask and bit.inv()
                    view.isPressed = false
                    refreshKeys()
                    true
                }
                else -> true
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun longToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    // ================= ROM picking / importing =================

    private fun romsDir(): File {
        val dir = File(filesDir, "roms")
        dir.mkdirs()
        return dir
    }

    private fun sanitizeName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun pickRom() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_PICK_ROM)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_ROM || resultCode != RESULT_OK) {
            return
        }
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            // Copy below still works with the transient grant.
        }
        val displayName = queryDisplayName(uri) ?: "game.gba"
        val input = try {
            contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        }
        if (input == null) {
            toast("Could not read that file")
            return
        }
        importRom(displayName, -1) { input }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Copy a ROM into files/roms/ (deduped by sanitized name + size),
     * remember it as the last ROM, and queue it for loading.
     * [openStream] is invoked at most once, and only if a copy is needed.
     */
    private fun importRom(displayName: String, size: Long, openStream: () -> InputStream?) {
        val dest = File(romsDir(), sanitizeName(displayName))
        val alreadyThere = dest.exists() && (size < 0 || dest.length() == size)
        if (!alreadyThere) {
            val input = openStream()
            if (input == null) {
                toast("Could not read $displayName")
                return
            }
            val copied = try {
                input.use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out) }
                }
                true
            } catch (e: Exception) {
                dbgLog("import failed for $displayName: ${e.message}")
                false
            }
            if (!copied) {
                toast("Could not import $displayName")
                return
            }
        }
        dbgLog("imported ROM ${dest.name} (${dest.length()} bytes)")
        prefs.edit().putString("lastRom", dest.absolutePath).apply()
        postCommand { doLoadRom(dest.absolutePath) }
    }

    // ================= ROM finder =================

    private data class RomCandidate(
        val name: String,
        val size: Long,
        val uri: Uri?,
        val file: File?,
        val source: String,
        var imported: Boolean = false,
        var archive: Boolean = false
    )

    private fun onFindRoms() {
        toast("Scanning for ROMs…")
        Thread {
            val found = mutableListOf<RomCandidate>()
            // 1) MediaStore pass
            try {
                val collection = MediaStore.Files.getContentUri("external")
                val projection = arrayOf(
                    MediaStore.Files.FileColumns._ID,
                    MediaStore.Files.FileColumns.DISPLAY_NAME,
                    MediaStore.Files.FileColumns.SIZE
                )
                val selection = (MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE ? OR " +
                    MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE ? OR " +
                    MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE ? OR " +
                    MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE ?")
                val args = arrayOf("%.gba", "%.agb", "%.bin", "%.zip")
                contentResolver.query(collection, projection, selection, args, null)?.use { cur ->
                    val idIdx = cur.getColumnIndex(MediaStore.Files.FileColumns._ID)
                    val nameIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                    val sizeIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                    while (cur.moveToNext()) {
                        val name = if (nameIdx >= 0) cur.getString(nameIdx) ?: continue else continue
                        val id = if (idIdx >= 0) cur.getLong(idIdx) else continue
                        val size = if (sizeIdx >= 0) cur.getLong(sizeIdx) else -1L
                        found.add(
                            RomCandidate(
                                name, size,
                                ContentUris.withAppendedId(collection, id),
                                null, "MediaStore",
                                archive = name.endsWith(".zip", ignoreCase = true)
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                dbgLog("MediaStore ROM scan failed: ${e.message}")
            }
            // 2) Recursive shared-storage pass, only with all-files access
            val hasAllFiles = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
            if (hasAllFiles) {
                try {
                    val rootDir = Environment.getExternalStorageDirectory()
                    if (rootDir != null) scanDir(rootDir, found, 0)
                } catch (e: Exception) {
                    dbgLog("file ROM scan failed: ${e.message}")
                }
            }
            // Dedupe by name+size, flag already-imported
            val importedNames = romsDir().listFiles()?.map { it.name }?.toSet() ?: emptySet()
            val seen = HashSet<String>()
            val deduped = found.filter { c ->
                seen.add(c.name.lowercase(Locale.US) + "|" + c.size)
            }.map { c ->
                c.imported = importedNames.contains(sanitizeName(c.name))
                c
            }.sortedWith(compareBy({ !it.name.endsWith(".gba", ignoreCase = true) }, { it.name.lowercase(Locale.US) }))
            dbgLog("ROM finder: ${deduped.size} candidate(s), allFiles=$hasAllFiles")
            runOnUiThread { showRomResults(deduped, hasAllFiles) }
        }.start()
    }

    private fun scanDir(dir: File, out: MutableList<RomCandidate>, depth: Int) {
        if (depth > 12 || out.size > 1000) return
        val entries = try {
            dir.listFiles()
        } catch (e: SecurityException) {
            null
        } ?: return
        for (f in entries) {
            if (out.size > 1000) return
            if (f.isDirectory) {
                if (!f.name.startsWith(".")) scanDir(f, out, depth + 1)
            } else {
                val lower = f.name.lowercase(Locale.US)
                if (lower.endsWith(".gba") || lower.endsWith(".agb") || lower.endsWith(".zip")) {
                    out.add(
                        RomCandidate(
                            f.name, f.length(), null, f, "Files",
                            archive = lower.endsWith(".zip")
                        )
                    )
                }
            }
        }
    }

    private fun showRomResults(results: List<RomCandidate>, hasAllFiles: Boolean) {
        if (results.isEmpty()) {
            val msg = StringBuilder("No GBA ROMs found.")
            if (!hasAllFiles) {
                msg.append("\n\nOnly the media index was searched. Grant all-files access for a full scan of shared storage.")
            }
            val builder = AlertDialog.Builder(this)
                .setTitle("Find ROMs")
                .setMessage(msg.toString())
                .setPositiveButton("OK", null)
            if (!hasAllFiles && Build.VERSION.SDK_INT >= 30) {
                builder.setNeutralButton("Grant access") { _, _ -> requestAllFilesAccess() }
            }
            builder.show()
            return
        }
        val labels = results.map { c ->
            val kb = if (c.size >= 0) " — ${c.size / 1024} KB" else ""
            val tags = StringBuilder()
            if (c.archive) tags.append(" [archive]")
            if (c.imported) tags.append(" [imported]")
            "${c.name}$kb$tags"
        }
        val listView = ListView(this)
        listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val title = if (hasAllFiles) {
            "Find ROMs — ${results.size} found"
        } else {
            "Find ROMs — ${results.size} found (media index only)"
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(listView)
            .setNegativeButton("Close", null)
        if (!hasAllFiles && Build.VERSION.SDK_INT >= 30) {
            builder.setNeutralButton("Full scan…") { _, _ -> requestAllFilesAccess() }
        }
        val dialog = builder.create()
        listView.setOnItemClickListener { _, _, position, _ ->
            val cand = results[position]
            dialog.dismiss()
            importCandidate(cand)
        }
        dialog.show()
    }

    private fun requestAllFilesAccess() {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (e2: Exception) {
                toast("Could not open the access settings")
            }
        }
        longToast("Grant all-files access, then tap Find ROMs again")
    }

    private fun importCandidate(cand: RomCandidate) {
        if (cand.imported) {
            val dest = File(romsDir(), sanitizeName(cand.name))
            if (dest.exists()) {
                prefs.edit().putString("lastRom", dest.absolutePath).apply()
                postCommand { doLoadRom(dest.absolutePath) }
                return
            }
        }
        val uri = cand.uri
        val file = cand.file
        importRom(cand.name, cand.size) {
            when {
                uri != null -> try {
                    contentResolver.openInputStream(uri)
                } catch (e: Exception) {
                    null
                }
                file != null -> try {
                    FileInputStream(file)
                } catch (e: Exception) {
                    null
                }
                else -> null
            }
        }
    }

    // ================= emulation thread =================

    private fun postCommand(cmd: () -> Unit) {
        commands.add(cmd)
    }

    private fun startEmu() {
        emuRunning = true
        emuThread = Thread {
            if (!NativeCore.nativeCreate()) {
                runOnUiThread { toast("Failed to start emulator core") }
            } else {
                setupAudio()
                val last = prefs.getString("lastRom", null)
                if (last != null && File(last).exists()) {
                    doLoadRom(last)
                }
            }
            val frameBudgetNs = 16_666_667L // ~60 fps per iteration
            while (emuRunning) {
                while (true) {
                    val cmd = commands.poll() ?: break
                    try {
                        cmd()
                    } catch (t: Throwable) {
                        // a failed command must never kill the emu thread
                        dbgLog("command failed: ${t.message}")
                    }
                }
                if (!NativeCore.nativeIsRomLoaded()) {
                    Thread.sleep(30)
                    continue
                }
                val frameStart = System.nanoTime()
                NativeCore.nativeSetKeys(keyMask.get())
                val speed = ffSpeed
                var i = 0
                while (i < speed) {
                    NativeCore.nativeRunFrame()
                    i++
                }
                copyFrame()
                if (speed == 1) {
                    drainAudio()
                } else {
                    drainAudioDiscard()
                }
                recordFrame()
                val elapsed = System.nanoTime() - frameStart
                val remaining = frameBudgetNs - elapsed
                if (remaining > 0) {
                    Thread.sleep(remaining / 1_000_000, (remaining % 1_000_000).toInt())
                }
            }
            audioTrack?.stop()
            audioTrack?.release()
            audioTrack = null
            NativeCore.nativeDestroy()
        }
        emuThread?.start()
    }

    /** Runs on the emulation thread. */
    private fun doLoadRom(path: String) {
        val ok = NativeCore.nativeLoadRom(path)
        if (ok) {
            currentRomPath = path
            val title = NativeCore.nativeGameTitle()
            dbgLog("ROM loaded: $path (title: $title)")
            runOnUiThread {
                statusText.text = title.ifEmpty { File(path).name }
                emptyText.visibility = View.GONE
            }
        } else {
            dbgLog("ROM load failed: $path")
            runOnUiThread { toast("Could not load that ROM") }
        }
    }

    private fun copyFrame() {
        val vb = NativeCore.nativeGetVideoBuffer() ?: return
        vb.rewind()
        val ib = vb.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        ib.get(rawPixels)
        // mColor is XBGR8: R in the low byte. Convert to ARGB_8888 ints.
        for (i in rawPixels.indices) {
            val p = rawPixels[i]
            val r = p and 0xFF
            val g = (p shr 8) and 0xFF
            val b = (p shr 16) and 0xFF
            argbPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        frameBitmap.setPixels(argbPixels, 0, GBA_W, 0, 0, GBA_W, GBA_H)
        imageView.post { imageView.setImageBitmap(frameBitmap) }
    }

    private fun setupAudio() {
        val rate = NativeCore.nativeGetSampleRate()
        val minBuf = AudioTrack.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            return
        }
        val at = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 2, 8192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        at.play()
        audioTrack = at
    }

    private fun drainAudio() {
        val at = audioTrack ?: return
        val frames = NativeCore.nativeReadAudio(audioBuffer, AUDIO_MAX_FRAMES)
        if (frames <= 0) {
            return
        }
        audioBuffer.rewind()
        audioBuffer.get(audioScratch, 0, frames * 4)
        at.write(audioScratch, 0, frames * 4, AudioTrack.WRITE_NON_BLOCKING)
    }

    /** Fast-forward: keep the core's audio buffer from backing up, but
     *  don't play the sped-up audio (standard emulator behavior: FF is
     *  silent). */
    private fun drainAudioDiscard() {
        NativeCore.nativeReadAudio(audioBuffer, AUDIO_MAX_FRAMES)
    }

    /** Debug recorder: one line per rendered frame into the ring. */
    private fun recordFrame() {
        var sum = 0
        var i = 0
        while (i < rawPixels.size) {
            sum += rawPixels[i]
            i += 97
        }
        val line = "f=${NativeCore.nativeFrameCounter()} t=${System.currentTimeMillis()} " +
            "keys=0x${Integer.toHexString(keyMask.get())} px=0x${Integer.toHexString(sum)} ff=${ffSpeed}x"
        synchronized(recorderRing) {
            recorderRing.addLast(line)
            while (recorderRing.size > RECORDER_CAP) recorderRing.removeFirst()
        }
    }

    // ================= fast-forward & control visibility =================

    private fun cycleFastForward() {
        ffSpeed = when (ffSpeed) {
            1 -> 2
            2 -> 4
            else -> 1
        }
        ffButton.text = if (ffSpeed == 1) "FF: Off" else "FF: ${ffSpeed}x"
        dbgLog("fast-forward set to ${ffSpeed}x")
        toast(if (ffSpeed == 1) "Fast-forward off" else "Fast-forward ${ffSpeed}x")
    }

    private fun setFastForward(enabled: Boolean, speed: Int) {
        ffSpeed = if (!enabled) 1 else when (speed) {
            4 -> 4
            2 -> 2
            else -> 2
        }
        runOnUiThread {
            ffButton.text = if (ffSpeed == 1) "FF: Off" else "FF: ${ffSpeed}x"
        }
        dbgLog("fast-forward set to ${ffSpeed}x (channel)")
    }

    private fun toggleControls() {
        controlsHidden = !controlsHidden
        prefs.edit().putBoolean("hideControls", controlsHidden).apply()
        applyControlsVisibility()
    }

    private fun applyControlsVisibility() {
        val vis = if (controlsHidden) View.GONE else View.VISIBLE
        controlsLayer.visibility = vis
        topContainer.visibility = vis
        showUiButton.visibility = if (controlsHidden) View.VISIBLE else View.GONE
        hideButton.text = if (controlsHidden) "Show UI" else "Hide UI"
    }

    // ================= save states =================

    private fun statePath(): String? {
        val rom = currentRomPath ?: return null
        val base = File(rom).nameWithoutExtension
        val dir = File(filesDir, "states")
        dir.mkdirs()
        return File(dir, "$base.ss1").absolutePath
    }

    private fun onSaveState() {
        val path = statePath()
        if (path == null) {
            toast("Load a ROM first")
            return
        }
        postCommand {
            val ok = NativeCore.nativeSaveState(path)
            dbgLog("save state $path -> $ok")
            runOnUiThread { toast(if (ok) "State saved" else "Save failed") }
        }
    }

    private fun onLoadState() {
        val path = statePath()
        if (path == null) {
            toast("Load a ROM first")
            return
        }
        if (!File(path).exists()) {
            toast("No saved state yet")
            return
        }
        postCommand {
            val ok = NativeCore.nativeLoadState(path)
            dbgLog("load state $path -> $ok")
            runOnUiThread { toast(if (ok) "State loaded" else "Load failed") }
        }
    }

    // ================= cheats (code entry; agent channel also calls these) =================

    private fun showCheatDialog() {
        val input = EditText(this)
        input.hint = "GameShark / CodeBreaker / Action Replay code"
        AlertDialog.Builder(this)
            .setTitle("Add cheat")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val code = input.text.toString().trim()
                if (code.isNotEmpty()) {
                    postCommand {
                        val ok = NativeCore.nativeAddCheat(code)
                        dbgLog("cheat add -> $ok")
                        runOnUiThread { toast(if (ok) "Cheat added" else "Cheat rejected") }
                    }
                }
            }
            .setNegativeButton("Clear all") { _, _ ->
                postCommand {
                    NativeCore.nativeClearCheats()
                    dbgLog("cheats cleared")
                    runOnUiThread { toast("Cheats cleared") }
                }
            }
            .setNeutralButton("Cancel", null)
            .show()
    }

    // ================= cheat modifier (memory search + freeze) =================

    private var modScanSize = 2 // bytes: 1, 2 or 4
    private var modScanActive = false
    private val modResults = mutableListOf<Long>() // packed (addr shl 32) or value

    private fun parseNumber(text: String): Long? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return try {
            if (t.startsWith("0x") || t.startsWith("0X")) {
                java.lang.Long.parseLong(t.substring(2), 16)
            } else {
                java.lang.Long.parseLong(t, 10)
            }
        } catch (e: NumberFormatException) {
            null
        }
    }

    private fun showCheatModifier() {
        if (!NativeCore.nativeIsRomLoaded()) {
            toast("Load a ROM first")
            return
        }
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(dp(16), dp(12), dp(16), dp(8))

        val valueInput = EditText(this)
        valueInput.hint = "Value (decimal or 0x…)"
        layout.addView(valueInput)

        val widthGroup = RadioGroup(this)
        widthGroup.orientation = RadioGroup.HORIZONTAL
        val widths = listOf(1 to "8-bit", 2 to "16-bit", 4 to "32-bit")
        for ((bytes, label) in widths) {
            val rb = RadioButton(this)
            rb.text = label
            rb.id = bytes
            widthGroup.addView(rb)
        }
        widthGroup.check(modScanSize)
        widthGroup.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId > 0) modScanSize = checkedId
        }
        layout.addView(widthGroup)

        val scanRow = LinearLayout(this)
        scanRow.orientation = LinearLayout.HORIZONTAL
        val firstBtn = Button(this)
        firstBtn.text = "First Scan"
        scanRow.addView(firstBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val eqBtn = Button(this)
        eqBtn.text = "Next: = Value"
        scanRow.addView(eqBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        layout.addView(scanRow)

        val filterRow = LinearLayout(this)
        filterRow.orientation = LinearLayout.HORIZONTAL
        for (label in listOf("Changed", "Unchanged", "Increased", "Decreased")) {
            val b = Button(this)
            b.text = label
            b.textSize = 11f
            filterRow.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            // Click listeners are wired by wireFilterRow() below, once the
            // status view exists.
        }
        layout.addView(filterRow)

        val status = TextView(this)
        status.tag = "modStatus"
        status.text = if (modScanActive) {
            "Scan active: ${modResults.size} shown"
        } else {
            "Enter the value you see in-game (e.g. item count), then First Scan.\nUse the item once and refine with the Next filters."
        }
        layout.addView(status)

        val resultsAdapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, mutableListOf())
        val resultsList = ListView(this)
        resultsList.adapter = resultsAdapter
        layout.addView(resultsList, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(150)))

        val locksLabel = TextView(this)
        locksLabel.text = "Locked values (tap to remove):"
        layout.addView(locksLabel)
        val locksAdapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, mutableListOf())
        val locksList = ListView(this)
        locksList.adapter = locksAdapter
        layout.addView(locksList, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90)))

        fun refreshResults() {
            resultsAdapter.clear()
            for (packed in modResults) {
                val addr = (packed ushr 32).toInt()
                val value = packed and 0xFFFFFFFFL
                resultsAdapter.add("0x${String.format("%08X", addr)}  =  $value")
            }
            resultsAdapter.notifyDataSetChanged()
        }

        fun refreshLocks() {
            locksAdapter.clear()
            postCommand {
                val raw = NativeCore.nativeFreezeList()
                val labels = mutableListOf<String>()
                if (raw.isNotEmpty()) {
                    for (entry in raw.split(";")) {
                        val parts = entry.split(",")
                        if (parts.size == 3) {
                            labels.add("0x${parts[0]}  (${parts[1]}-byte) locked at ${parts[2]}")
                        }
                    }
                }
                runOnUiThread {
                    locksAdapter.clear()
                    locksAdapter.addAll(labels)
                    locksAdapter.notifyDataSetChanged()
                }
            }
        }

        firstBtn.setOnClickListener {
            val value = parseNumber(valueInput.text.toString())
            if (value == null) {
                toast("Enter a number first")
                return@setOnClickListener
            }
            val size = modScanSize
            postCommand {
                val count = NativeCore.nativeMemScanFirst(size, value)
                runOnUiThread {
                    if (count < 0) {
                        status.text = "Scan failed — is a ROM loaded?"
                        modScanActive = false
                    } else {
                        modScanActive = true
                        status.text = "First scan: $count match(es). Change the value in-game, then refine."
                        dbgLog("memscan first size=$size value=$value -> $count")
                        refreshScanResults { refreshResults() }
                    }
                }
            }
        }

        eqBtn.setOnClickListener {
            if (!modScanActive) {
                toast("Run a First Scan first")
                return@setOnClickListener
            }
            val value = parseNumber(valueInput.text.toString())
            if (value == null) {
                toast("Enter a number first")
                return@setOnClickListener
            }
            postCommand {
                val count = NativeCore.nativeMemScanNext(0, value)
                runOnUiThread {
                    if (count >= 0) {
                        status.text = "Refined: $count match(es) left."
                        dbgLog("memscan next eq $value -> $count")
                        refreshScanResults { refreshResults() }
                    }
                }
            }
        }

        // Wire the filter-row buttons (they were created before status existed
        // in scope order, so re-wire here with the real status view).
        wireFilterRow(filterRow, status) { refreshResults() }

        resultsList.setOnItemClickListener { _, _, position, _ ->
            if (position >= modResults.size) return@setOnItemClickListener
            val packed = modResults[position]
            val addr = (packed ushr 32).toInt()
            val current = packed and 0xFFFFFFFFL
            val lockInput = EditText(this)
            lockInput.setText(current.toString())
            lockInput.hint = "Lock value"
            AlertDialog.Builder(this)
                .setTitle("Lock 0x${String.format("%08X", addr)}")
                .setMessage("The value at this address will be re-written every frame so it never changes.")
                .setView(lockInput)
                .setPositiveButton("Lock") { _, _ ->
                    val lockValue = parseNumber(lockInput.text.toString())
                    if (lockValue == null) {
                        toast("Enter a number")
                        return@setPositiveButton
                    }
                    val size = modScanSize
                    postCommand {
                        val ok = NativeCore.nativeFreezeAdd(addr, size, lockValue)
                        dbgLog("freeze add 0x${Integer.toHexString(addr)} size=$size value=$lockValue -> $ok")
                        runOnUiThread {
                            toast(if (ok) "Locked at $lockValue" else "Could not lock (list full?)")
                            if (ok) refreshLocks()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        locksList.setOnItemClickListener { _, _, position, _ ->
            postCommand {
                val raw = NativeCore.nativeFreezeList()
                val entries = if (raw.isEmpty()) emptyList() else raw.split(";")
                if (position < entries.size) {
                    val addr = entries[position].split(",").firstOrNull()?.toIntOrNull(16)
                    if (addr != null) {
                        runOnUiThread {
                            AlertDialog.Builder(this)
                                .setTitle("Remove lock?")
                                .setMessage("Stop freezing 0x${String.format("%08X", addr)}?")
                                .setPositiveButton("Remove") { _, _ ->
                                    postCommand {
                                        NativeCore.nativeFreezeRemove(addr)
                                        dbgLog("freeze removed 0x${Integer.toHexString(addr)}")
                                        runOnUiThread { refreshLocks() }
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                    }
                }
            }
        }

        refreshResults()
        refreshLocks()

        AlertDialog.Builder(this)
            .setTitle("Cheat Modifier")
            .setView(layout)
            .setNegativeButton("Close", null)
            .show()
    }

    /** Wire the Changed/Unchanged/Increased/Decreased buttons (modes 1–4). */
    private fun wireFilterRow(filterRow: LinearLayout, status: TextView, refresh: () -> Unit) {
        val modes = intArrayOf(1, 2, 3, 4)
        for (i in 0 until filterRow.childCount) {
            val b = filterRow.getChildAt(i) as? Button ?: continue
            val mode = modes[i]
            b.setOnClickListener {
                if (!modScanActive) {
                    toast("Run a First Scan first")
                    return@setOnClickListener
                }
                postCommand {
                    val count = NativeCore.nativeMemScanNext(mode, 0L)
                    runOnUiThread {
                        if (count >= 0) {
                            status.text = "Refined: $count match(es) left."
                            dbgLog("memscan next mode=$mode -> $count")
                            refreshScanResults(refresh)
                        }
                    }
                }
            }
        }
    }

    /** Snapshot the first [SCAN_LIST_CAP] scan results into [modResults]. Runs the native reads on the emu thread. */
    private fun refreshScanResults(done: () -> Unit) {
        postCommand {
            val count = NativeCore.nativeMemScanCount()
            val snapshot = mutableListOf<Long>()
            var i = 0
            while (i < count && i < SCAN_LIST_CAP) {
                val packed = NativeCore.nativeMemScanGet(i)
                if (packed != -1L) snapshot.add(packed)
                i++
            }
            runOnUiThread {
                modResults.clear()
                modResults.addAll(snapshot)
                done()
            }
        }
    }

    // ================= debug recorder =================

    private fun onDebugCapture() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val bundleName = "debug-$stamp"
        val dir = File(File(filesDir, "debug"), bundleName)
        dir.mkdirs()
        postCommand {
            val stateFile = File(dir, "state.ss1")
            val stateOk = if (NativeCore.nativeIsRomLoaded()) {
                NativeCore.nativeSaveState(stateFile.absolutePath)
            } else {
                false
            }
            val text = buildString {
                append("Igris GBA debug bundle\n")
                append("captured: ${Date()}\n")
                val pi = packageManager.getPackageInfo(packageName, 0)
                append("app: versionName=${pi.versionName} versionCode=${pi.versionCode}\n")
                append("device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
                append("bridge: ${NativeCore.nativeVersion()}\n")
                append("rom: ${currentRomPath ?: "(none)"} title=${NativeCore.nativeGameTitle()}\n")
                append("frame: ${NativeCore.nativeFrameCounter()} ff=${ffSpeed}x controlsHidden=$controlsHidden\n")
                append("save state captured at tap: $stateOk (${stateFile.name})\n")
                append("\n--- frame ring: last ~5 seconds (oldest first) ---\n")
                synchronized(recorderRing) {
                    for (line in recorderRing) append(line).append('\n')
                }
                append("\n--- app log ring (oldest first) ---\n")
                synchronized(logRing) {
                    for (line in logRing) append(line).append('\n')
                }
            }
            val logFile = File(dir, "recorder.txt")
            try {
                logFile.writeText(text)
            } catch (e: Exception) {
                // reported below via toast on the UI thread
            }
            dbgLog("debug bundle saved: ${dir.absolutePath} state=$stateOk")
            runOnUiThread { showDebugSavedDialog(dir, logFile, stateOk) }
        }
        toast("Capturing debug bundle…")
    }

    private fun showDebugSavedDialog(dir: File, logFile: File, stateOk: Boolean) {
        val msg = "Saved to:\n${dir.absolutePath}\n\nContents: recorder.txt (last ~5 s of frames + app log)" +
            if (stateOk) ", state.ss1 (save state at tap time)." else "."
        AlertDialog.Builder(this)
            .setTitle("Debug bundle saved")
            .setMessage(msg)
            .setPositiveButton("Share log") { _, _ ->
                val uri = Uri.Builder()
                    .scheme("content")
                    .authority("com.igris.gbaemu.files")
                    .appendPath("debug")
                    .appendPath(dir.name)
                    .appendPath(logFile.name)
                    .build()
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "Share debug log"))
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ================= Connect to Igris (channel client) =================

    // v5: no hard-coded fallback. Only a channel URL the owner saved in
    // the channelUrl pref is ever used; a value stored by an earlier
    // install is preserved untouched, and a fresh install starts with
    // no channel configured.
    private fun channelBase(): String =
        (prefs.getString("channelUrl", "") ?: "")
            .trim().trimEnd('/')

    private fun onConnect() {
        val base = channelBase()
        if (base.isEmpty()) {
            showChannelUrlDialog(
                "Channel not configured.\n\nThis app has no built-in channel. " +
                    "Enter the base URL of your own channel (the folder that holds " +
                    "manifest.json and commands.json). Updates and queued commands " +
                    "are fetched from there.\n\nNew to this? Tap Agent setup for " +
                    "the full how-to."
            )
            return
        }
        toast("Contacting channel…")
        dbgLog("channel sync started: $base")
        Thread { doChannelSync(base) }.start()
    }

    private fun showChannelUrlDialog(message: String) {
        val input = EditText(this)
        input.setText(channelBase())
        input.hint = "https://example.org/my-channel"
        AlertDialog.Builder(this)
            .setTitle("Channel URL")
            .setMessage(message)
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val url = input.text.toString().trim().trimEnd('/')
                prefs.edit().putString("channelUrl", url).apply()
                dbgLog("channel URL set: $url")
                if (url.isNotEmpty()) onConnect() else toast("Channel URL cleared")
            }
            .setNeutralButton("Agent setup") { _, _ -> showAgentSetup() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * v5: owner-agnostic setup guide. This app ships with no built-in
     * channel and no account: any owner can plug in any AI agent by
     * pointing the app at a channel folder the owner controls. Written
     * for any owner and any agent — no names, no specific repository.
     */
    private fun showAgentSetup() {
        val text = TextView(this)
        text.text = AGENT_SETUP_TEXT
        text.textSize = 14f
        text.setPadding(dp(20), dp(12), dp(20), dp(12))
        val scroll = ScrollView(this)
        scroll.addView(text)
        AlertDialog.Builder(this)
            .setTitle("Agent setup")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    /** HTTP GET; returns the body. Throws FileNotFoundException on 404. */
    private fun httpGetText(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.requestMethod = "GET"
        val code = conn.responseCode
        if (code == 404) {
            conn.disconnect()
            throw FileNotFoundException(url)
        }
        if (code !in 200..299) {
            conn.disconnect()
            throw java.io.IOException("HTTP $code for $url")
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return text
    }

    private fun doChannelSync(base: String) {
        val results = mutableListOf<String>()
        var updateManifest: JSONObject? = null
        // --- update check ---
        try {
            val manifest = JSONObject(httpGetText("$base/manifest.json"))
            val latest = manifest.optInt("latestVersionCode", -1)
            val mine = packageManager.getPackageInfo(packageName, 0).versionCode
            if (latest > mine) {
                updateManifest = manifest
                results.add("Update available: versionCode $latest (you have $mine).")
                val notes = manifest.optString("notes", "")
                if (notes.isNotEmpty()) results.add("Notes: $notes")
            } else {
                results.add("App is up to date (versionCode $mine).")
            }
            dbgLog("channel manifest: latest=$latest mine=$mine")
        } catch (e: Exception) {
            results.add("Update check failed: ${e.message}")
            dbgLog("channel manifest failed: ${e.message}")
        }
        // --- queued commands ---
        try {
            val cmds = JSONArray(httpGetText("$base/commands.json"))
            val done = (prefs.getStringSet("appliedCmdIds", emptySet()) ?: emptySet()).toMutableSet()
            var applied = 0
            val notes = mutableListOf<String>()
            var i = 0
            while (i < cmds.length()) {
                val c = cmds.optJSONObject(i)
                i++
                if (c == null) continue
                val id = c.optString("id", "")
                if (id.isEmpty() || done.contains(id)) continue
                if (applyChannelCommand(base, c, notes)) {
                    done.add(id)
                    applied++
                }
            }
            if (applied > 0) {
                prefs.edit().putStringSet("appliedCmdIds", done).apply()
                results.add("Applied $applied queued command(s).")
                dbgLog("channel commands applied: $applied")
            } else {
                results.add("No new queued commands.")
            }
            results.addAll(notes)
        } catch (e: FileNotFoundException) {
            results.add("No commands file on the channel (none queued).")
        } catch (e: Exception) {
            results.add("Commands fetch failed: ${e.message}")
            dbgLog("channel commands failed: ${e.message}")
        }
        val manifestForUi = updateManifest
        runOnUiThread {
            val builder = AlertDialog.Builder(this)
                .setTitle("Connect to Igris")
                .setMessage(results.joinToString("\n"))
                .setNegativeButton("Close", null)
                .setNeutralButton("Edit URL") { _, _ ->
                    showChannelUrlDialog("Channel base URL:")
                }
            if (manifestForUi != null) {
                builder.setPositiveButton("Download update") { _, _ ->
                    Thread { downloadUpdate(base, manifestForUi) }.start()
                }
            }
            builder.show()
        }
    }

    /** Returns true when the command was recognized and queued/applied. */
    private fun applyChannelCommand(base: String, c: JSONObject, notes: MutableList<String>): Boolean {
        val payload = c.optJSONObject("payload") ?: JSONObject()
        return when (c.optString("type")) {
            "apply_cheat" -> {
                val code = payload.optString("code", "")
                if (code.isEmpty()) {
                    false
                } else {
                    postCommand {
                        val ok = NativeCore.nativeAddCheat(code)
                        dbgLog("channel cheat add -> $ok")
                    }
                    true
                }
            }
            "clear_cheats" -> {
                postCommand {
                    NativeCore.nativeClearCheats()
                    dbgLog("channel cheats cleared")
                }
                true
            }
            "save_state" -> {
                onSaveStateFromChannel()
            }
            "load_state" -> {
                val path = statePath()
                if (path == null || !File(path).exists()) {
                    false
                } else {
                    postCommand {
                        val ok = NativeCore.nativeLoadState(path)
                        dbgLog("channel load state -> $ok")
                    }
                    true
                }
            }
            "set_fast_forward" -> {
                setFastForward(payload.optBoolean("enabled", false), payload.optInt("speed", 2))
                true
            }
            "deliver_rom" -> deliverRom(base, payload, notes)
            else -> false
        }
    }

    /**
     * v6: deliver_rom — download a ROM file from the channel into the
     * app's ROM library (files/roms/, the same folder imports use).
     * Runs synchronously on the channel-sync thread. The SHA-256 is
     * mandatory: a missing checksum or any mismatch refuses the file.
     * Only plain file names ending .gba/.agb/.bin/.zip are accepted
     * (path separators rejected), and downloads are capped at 64 MB.
     * The ROM is only added to the library — nothing auto-loads and a
     * running game is never interrupted. Returns false on any refusal
     * so the command stays queued and can succeed on a later sync once
     * the publisher fixes it.
     */
    private fun deliverRom(base: String, payload: JSONObject, notes: MutableList<String>): Boolean {
        val name = payload.optString("name", "").trim()
        val urlStr = payload.optString("url", "").trim()
        val expected = payload.optString("sha256", "").trim().lowercase(Locale.US)
        fun refuse(reason: String): Boolean {
            val label = if (name.isEmpty()) "(unnamed)" else name
            notes.add("ROM delivery refused ($label): $reason")
            dbgLog("deliver_rom refused ($label): $reason")
            return false
        }
        if (name.isEmpty() || name.contains('/') || name.contains('\\') ||
            name == "." || name == ".."
        ) {
            return refuse("name must be a plain file name")
        }
        val lower = name.lowercase(Locale.US)
        if (!(lower.endsWith(".gba") || lower.endsWith(".agb") ||
                lower.endsWith(".bin") || lower.endsWith(".zip"))
        ) {
            return refuse("only .gba, .agb, .bin or .zip files are accepted")
        }
        if (urlStr.isEmpty()) return refuse("no download URL")
        if (!expected.matches(Regex("[0-9a-f]{64}"))) {
            return refuse("a sha256 checksum is required")
        }
        val dest = File(romsDir(), sanitizeName(name))
        if (dest.exists() && sha256Hex(dest) == expected) {
            notes.add("ROM already in library: ${dest.name}")
            dbgLog("deliver_rom: ${dest.name} already present and verified")
            return true
        }
        val part = File(romsDir(), dest.name + ".part")
        try {
            val url = URL(URL("$base/"), urlStr)
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return refuse("HTTP ${conn.responseCode} for $urlStr")
            }
            val cap = 64L * 1024 * 1024
            var total = 0L
            var tooBig = false
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > cap) {
                            tooBig = true
                            break
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            conn.disconnect()
            if (tooBig) {
                part.delete()
                return refuse("file exceeds the 64 MB limit")
            }
            val actual = sha256Hex(part)
            if (actual != expected) {
                part.delete()
                return refuse("checksum mismatch")
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
        } catch (e: Exception) {
            part.delete()
            return refuse("download failed: ${e.message}")
        }
        notes.add("ROM delivered: ${dest.name}")
        dbgLog("deliver_rom: ${dest.name} delivered (${dest.length()} bytes, sha256 verified)")
        return true
    }

    private fun onSaveStateFromChannel(): Boolean {
        val path = statePath() ?: return false
        postCommand {
            val ok = NativeCore.nativeSaveState(path)
            dbgLog("channel save state -> $ok")
        }
        return true
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun downloadUpdate(base: String, manifest: JSONObject) {
        try {
            val expectedHash = manifest.optString("sha256", "").trim().lowercase(Locale.US)
            if (expectedHash.isEmpty()) {
                runOnUiThread {
                    longToast("Update refused: the channel manifest has no sha256 checksum.")
                }
                dbgLog("update refused: manifest without sha256")
                return
            }
            val apkUrl = manifest.getString("apkUrl")
            val url = URL(URL("$base/"), apkUrl)
            val dir = File(filesDir, "updates")
            dir.mkdirs()
            val dest = File(dir, "update.apk")
            var needDownload = true
            if (dest.exists() && sha256Hex(dest) == expectedHash) {
                needDownload = false
                dbgLog("update APK already downloaded and verified")
            }
            if (needDownload) {
                runOnUiThread { toast("Downloading update…") }
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 60_000
                if (conn.responseCode !in 200..299) {
                    throw java.io.IOException("HTTP ${conn.responseCode} for $url")
                }
                conn.inputStream.use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
                conn.disconnect()
                val actual = sha256Hex(dest)
                if (actual != expectedHash) {
                    dest.delete()
                    runOnUiThread { longToast("Update refused: checksum mismatch.") }
                    dbgLog("update checksum mismatch: $actual != $expectedHash")
                    return
                }
                dbgLog("update downloaded and verified (${dest.length()} bytes)")
            }
            runOnUiThread { launchInstaller(dest) }
        } catch (e: Exception) {
            dbgLog("update download failed: ${e.message}")
            runOnUiThread { longToast("Update failed: ${e.message}") }
        }
    }

    private fun launchInstaller(apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            longToast("Allow “install unknown apps” for Igris GBA, then tap Connect again — the verified update is kept.")
            try {
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            } catch (e: Exception) {
                // settings screen unavailable; the toast explains the step
            }
            return
        }
        val uri = Uri.Builder()
            .scheme("content")
            .authority("com.igris.gbaemu.files")
            .appendPath("updates")
            .appendPath(apk.name)
            .build()
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            longToast("Could not launch the installer: ${e.message}")
        }
    }

    // ================= Backbone / standard gamepad =================

    private fun gamepadBit(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> KEY_A
        KeyEvent.KEYCODE_BUTTON_B -> KEY_B
        KeyEvent.KEYCODE_BUTTON_L1 -> KEY_L
        KeyEvent.KEYCODE_BUTTON_R1 -> KEY_R
        KeyEvent.KEYCODE_BUTTON_START -> KEY_START
        KeyEvent.KEYCODE_BUTTON_SELECT -> KEY_SELECT
        KeyEvent.KEYCODE_DPAD_UP -> KEY_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> KEY_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> KEY_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> KEY_RIGHT
        else -> 0
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // v2 gamepad combos: R2 cycles fast-forward, L2 toggles the
        // on-screen controls (Backbone play with a clean screen).
        if (event.repeatCount == 0 && keyCode == KeyEvent.KEYCODE_BUTTON_R2) {
            cycleFastForward()
            return true
        }
        if (event.repeatCount == 0 && keyCode == KeyEvent.KEYCODE_BUTTON_L2) {
            toggleControls()
            return true
        }
        val bit = gamepadBit(keyCode)
        if (bit != 0) {
            if (event.repeatCount == 0) {
                padButtonMask = padButtonMask or bit
                refreshKeys()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_R2 || keyCode == KeyEvent.KEYCODE_BUTTON_L2) {
            return true
        }
        val bit = gamepadBit(keyCode)
        if (bit != 0) {
            padButtonMask = padButtonMask and bit.inv()
            refreshKeys()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val fromPad = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (fromPad && event.action == MotionEvent.ACTION_MOVE) {
            var m = 0
            val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            val stickX = event.getAxisValue(MotionEvent.AXIS_X)
            val stickY = event.getAxisValue(MotionEvent.AXIS_Y)
            if (hatX < -0.5f || stickX < -0.5f) m = m or KEY_LEFT
            if (hatX > 0.5f || stickX > 0.5f) m = m or KEY_RIGHT
            if (hatY < -0.5f || stickY < -0.5f) m = m or KEY_UP
            if (hatY > 0.5f || stickY > 0.5f) m = m or KEY_DOWN
            padAxisMask = m
            refreshKeys()
            return true
        }
        return super.onGenericMotionEvent(event)
    }
}
