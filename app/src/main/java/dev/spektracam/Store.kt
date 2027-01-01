package dev.spektracam

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/** Persistence of the look library, the control layout and Lab samples. */
class Store(private val context: Context) {

    val prefs: SharedPreferences = context.getSharedPreferences("spektracam", Context.MODE_PRIVATE)

    // ---------- looks ----------

    fun loadLibrary(): LookLibrary {
        val stored = prefs.getString("looks2", null)
        if (stored != null) {
            return LookLibrary.parse(stored, prefs.getString("slots2", null), prefs.getString("activeLook", null), prefs.getString("working2", null),
                prefs.getString("folders1", null), prefs.getString("lastUsed1", null), prefs.getString("filmOverrides1", null))
        }
        // First run of 0.8: turn the 0.7 quick slots and current settings into looks.
        val old = (0 until 4).map { prefs.getString("slot_$it", null) }
        val keys = listOf("ev", "warm", "tint", "awb", "strength", "contrast", "saturation", "shadows", "highlights", "grain", "halation")
        val current = if (prefs.contains("stock"))
            (listOf("stock=${prefs.getInt("stock", 1)}") + keys.filter { prefs.contains("p_$it") }.map { "$it=${prefs.getInt("p_$it", 100)}" }).joinToString(";")
        else null
        val lib = LookLibrary.migrate(old, current, prefs.getInt("activeSlot", -1))
        // 1.5.157: a new install (nothing from 0.7 to carry over) starts with one favourite per film type
        // ([seedStartFavourites], once the bundled packs are in).
        if (old.all { it == null } && current == null) prefs.edit().putBoolean(START_FAVS_PENDING, true).apply()
        saveLibrary(lib)
        return lib
    }

    /**
     * 1.5.53 (Tom): the look packs made for him ship with the app (assets/packs: film pack 3, film pack 4, Leica looks v3).
     * Once, every pack look whose name isn't in the library yet is added, each pack in its own folder with its sections as
     * subfolders; looks he already has (by name) are left alone, so nothing is doubled.
     */
    /**
     * Adds the looks of each bundled pack (assets/packs) once: a pack's looks whose names aren't in the library yet,
     * in a folder of their own with section subfolders. 1.5.68: remembered per file (pref packsSeeded), so a pack
     * added in a later version is seeded too; the three packs of 1.5.53 count as seeded when packs1553 is set.
     */
    /**
     * 1.5.84: bundled looks that changed after their pack was seeded (bleach bypass, filters, white balance saved with
     * the look). A look in the library with the same name and still the old recipe gets the new one; edited looks stay.
     */
    fun updateBundledLooks() {
        updateBundledLooks("packUpd1584", PACK_UPDATES_1584)
        updateBundledLooks("packUpd1593", PACK_UPDATES_1593)
        editedLooksWb()
        autoWb15119()
        updateBundledLooks("packUpd15189", PACK_UPDATES_15189)
        for ((pref, file, names) in ADDED_LOOKS) addToPack(pref, file, names)
    }
    /**
     * 1.5.185: looks added to a bundled pack [file] after it was seeded join its folder (and section subfolder) once. If
     * the folder is gone they go in the library only; a look of that name stays as it is. A pack not seeded yet
     * brings them itself.
     */
    private fun addToPack(pref: String, file: String, names: List<String>) {
        if (prefs.getBoolean(pref, false)) return
        try {
            if (file in prefs.getString("packsSeeded", null).orEmpty().split(',')) {
                val res = Recipe.parseShareCodes(context.assets.open("packs/$file").bufferedReader().use { it.readText() })
                val lib = loadLibrary()
                val have = lib.names().map { it.lowercase() }.toHashSet()
                var changed = false
                res.looks.forEachIndexed { i, (name, r) ->
                    if (name !in names || name.lowercase() in have) return@forEachIndexed
                    val e = lib.add(name, r)
                    val top = lib.folders.firstOrNull { it.name == importFolderName(file) }
                    val sub = top?.let { t -> lib.children(t.id).firstOrNull { it.name == res.sections.getOrNull(i) } }
                    (sub ?: top)?.let { lib.addToFolder(it.id, e.id) }
                    changed = true
                }
                if (changed) saveLibrary(lib)
            }
        } catch (e: Exception) { android.util.Log.w("Store", "pack additions", e) }
        prefs.edit().putBoolean(pref, true).apply()
    }
    /**
     * 1.5.119 (Tom): "back to auto WB as default for stocks not explicitly daylight or night balanced". Built-in film
     * looks and bundled pack looks that 1.5.93/1.5.94 gave Daylight go back to Auto unless their stock is a D stock.
     * Tungsten stays (only T stocks and night looks have it). Looks of Tom's own are left as they are.
     */
    private fun autoWb15119() {
        if (prefs.getBoolean("lookWb15119", false)) return
        try {
            val lib = loadLibrary()
            var changed = false
            fun fix(id: String, r: Recipe) {
                if (r.wb != 1 || r.base in LookTypes.D_BASES || r.base == "vision200t" || r.base == "vision500t") return
                val n = r.copy(wb = 0)
                lib.replace(id, recipe = n); if (lib.activeId == id) lib.working = n; changed = true
            }
            for ((id, r) in lib.filmOverrides.toMap()) fix(id, r)
            val bundled = HashSet<String>()
            PACK_UPDATES_1593.forEach { bundled += it.first.lowercase() }
            try {
                for (f in context.assets.list("packs").orEmpty()) Recipe.parseShareCodes(context.assets.open("packs/$f").bufferedReader().use { it.readText() })
                    .looks.forEach { bundled += it.first.lowercase() }
            } catch (e: Exception) { }
            for (e in lib.looks.toList()) if (e.name.trim().lowercase() in bundled) fix(e.id, e.recipe)
            if (changed) saveLibrary(lib)
        } catch (e: Exception) { android.util.Log.w("Store", "look wb 1.5.119", e) }
        prefs.edit().putBoolean("lookWb15119", true).apply()
    }
    /**
     * 1.5.94 (Tom): looks edited before 1.5.93 get the film's white balance too: built-in film looks and bundled pack
     * looks (by name) that save none take Daylight / Tungsten from their stock. A white balance already saved stays.
     */
    private fun editedLooksWb() {
        if (prefs.getBoolean("lookWb1594", false)) return
        try {
            val lib = loadLibrary()
            var changed = false
            fun fix(id: String, r: Recipe, wb: Int) {
                if (r.wb >= 0 || wb < 0) return
                val n = r.copy(wb = wb)
                lib.replace(id, recipe = n); if (lib.activeId == id) lib.working = n; changed = true
            }
            for ((id, r) in lib.filmOverrides.toMap()) fix(id, r, LookLibrary.filmDefault(r.base).wb)
            val pack = PACK_UPDATES_1593.associate { it.first.lowercase() to (Recipe.decode(it.third)?.wb ?: -1) }
            for (e in lib.looks.toList()) pack[e.name.trim().lowercase()]?.let { fix(e.id, e.recipe, it) }
            if (changed) saveLibrary(lib)
        } catch (e: Exception) { android.util.Log.w("Store", "look wb", e) }
        prefs.edit().putBoolean("lookWb1594", true).apply()
    }
    private fun updateBundledLooks(pref: String, updates: List<Triple<String, String, String>>) {
        if (prefs.getBoolean(pref, false)) return
        try {
            val lib = loadLibrary()
            var changed = false
            for ((name, old, new) in updates) {
                val o = Recipe.decode(old) ?: continue; val n = Recipe.decode(new) ?: continue
                for (e in lib.looks.toList()) if (e.name.trim().equals(name, ignoreCase = true) && e.recipe == o) {
                    lib.replace(e.id, recipe = n); if (lib.activeId == e.id) lib.working = n; changed = true
                }
            }
            if (changed) saveLibrary(lib)
        } catch (e: Exception) { android.util.Log.w("Store", "pack updates", e) }
        prefs.edit().putBoolean(pref, true).apply()
    }

    fun seedBundledPacks() {
        val seeded = (prefs.getString("packsSeeded", null)?.split(',')?.filter { it.isNotBlank() }
            ?: if (prefs.getBoolean("packs1553", false)) PACKS_1553 else emptyList()).toMutableSet()
        val files = try { context.assets.list("packs").orEmpty().sorted() } catch (e: Exception) { emptyList() }
        val todo = files.filter { it !in seeded }
        if (todo.isEmpty() && prefs.contains("packsSeeded")) return
        try {
            val lib = loadLibrary()
            val have = lib.names().map { it.lowercase() }.toHashSet()
            var changed = false
            for (f in todo) {
                val res = Recipe.parseShareCodes(context.assets.open("packs/$f").bufferedReader().use { it.readText() })
                val idx = res.looks.indices.filter { res.looks[it].first.lowercase() !in have }
                if (idx.isNotEmpty()) {
                    val added = idx.map { lib.add(res.looks[it].first, res.looks[it].second) }
                    lib.addImportFolder(importFolderName(f), added.map { it.id }, idx.map { res.sections.getOrNull(it) })
                    added.forEach { have += it.name.lowercase() }
                    changed = true
                }
                seeded += f
            }
            if (changed) saveLibrary(lib)
        } catch (e: Exception) { android.util.Log.w("Store", "bundled packs", e) }
        prefs.edit().putBoolean("packs1553", true).putString("packsSeeded", seeded.sorted().joinToString(",")).apply()
        seedStartFavourites()
    }

    /**
     * 1.5.205 (Tom): his own views are the defaults, for photo and video. The styled packs (Jamtuna moods, the film packs,
     * bleach bypass, film physics) move into one folder, "Custom looks"; that folder and the Leica-inspired one stay in the
     * library but are off as views. Once: a photo list someone arranged keeps its order and switches, and video gets
     * the same list; without one, both get [StripViews.defaults].
     */
    fun defaultViews15205() {
        if (prefs.getBoolean("views15205", false)) return
        try {
            val lib = loadLibrary()
            val photo = StripViews.parseOrder(prefs.getString(stripKey("stripViews", false), null))
            val packs = CUSTOM_PACKS.mapNotNull { f -> lib.folders.firstOrNull { !it.builtIn && it.parent == null && it.name == importFolderName(f) } }
            if (packs.isNotEmpty()) {
                val top = lib.folders.firstOrNull { !it.builtIn && it.parent == null && it.name == CUSTOM_LOOKS } ?: lib.addFolder(CUSTOM_LOOKS)
                packs.forEach { lib.moveFolderTo(it.id, top.id) }
                saveLibrary(lib)
            }
            if (photo.isEmpty()) {
                val mine = smartViews
                val added = StripViews.DEFAULT_SMARTS.filter { d -> mine.none { it.id == d.id } }
                smartViews = added + mine
                StripViews.defaults(lib, smartViews).let { setViewItems(it, video = false); setViewItems(it, video = true) }
            } else StripViews.foldersOff(StripViews.effective(photo, lib, smartViews), lib).let { setViewItems(it, video = false); setViewItems(it, video = true) }
        } catch (e: Exception) { android.util.Log.w("Store", "default views", e) }
        prefs.edit().putBoolean("views15205", true).apply()
    }

    /**
     * 1.5.205 (Tom): the two-finger defaults swapped (up / down = flip, sideways = photo / video). A direction saved with
     * its old default takes the new one; anything else someone chose stays.
     */
    fun twoFingers15205() {
        if (prefs.getBoolean("two15205", false)) return
        val e = prefs.edit()
        for (d in "urdl") if (prefs.getString("two_$d", null) == (if (d == 'l' || d == 'r') "flip" else "video")) e.remove("two_$d")
        e.putBoolean("two15205", true).apply()
    }

    /**
     * 1.5.157 (Tom: "pick one look from each category to put in the initial favorites ... Portra 400, Cinestill 800,
     * Tri-x"; Standard camera not among them): on a new install only, Favourites (the Quick folder) holds one look per
     * film type, and the first is the look in use. Anyone who already has a library keeps their favourites.
     */
    fun seedStartFavourites() {
        if (!prefs.getBoolean(START_FAVS_PENDING, false)) return
        try {
            val lib = loadLibrary()
            val ids = START_FAVOURITES.mapNotNull { n -> if (n.startsWith(LookLibrary.FILM_PREFIX)) lib.byId(n)?.id else lib.looks.firstOrNull { it.name == n }?.id }
            if (ids.isNotEmpty()) {
                lib.slots.clear()
                ids.forEach { lib.pin(it) }
                lib.activate(ids.first())
                saveLibrary(lib)
            }
        } catch (e: Exception) { android.util.Log.w("Store", "start favourites", e) }
        prefs.edit().remove(START_FAVS_PENDING).apply()
    }

    /**
     * 1.5.77 (Tom): photo and video each remember their own last look (and its unsaved edits).
     * [saveModeLook] keeps what's on screen for the mode being left; [restoreModeLook] puts back the other mode's,
     * false when that mode has none yet (then the current look carries over). A deleted look falls back to its recipe.
     */
    fun saveModeLook(video: Boolean, lib: LookLibrary) {
        prefs.edit().putString(if (video) "lookVideo" else "lookPhoto", (lib.activeId ?: "") + "\n" + lib.working.encode()).apply()
    }
    fun restoreModeLook(video: Boolean, lib: LookLibrary): Boolean {
        val s = prefs.getString(if (video) "lookVideo" else "lookPhoto", null) ?: return false
        val id = s.substringBefore('\n').ifEmpty { null }
        val r = Recipe.decode(s.substringAfter('\n', ""))
        lib.activeId = lib.byId(id)?.id
        lib.working = r ?: lib.active?.recipe ?: Recipe.NONE
        lib.activeId?.let { lib.lastUsed[it] = System.currentTimeMillis() }
        return true
    }

    fun saveLibrary(lib: LookLibrary) {
        prefs.edit()
            .putString("looks2", lib.serializeLooks())
            .putString("slots2", lib.serializeSlots())
            .putString("activeLook", lib.activeId ?: "")
            .putString("working2", lib.working.encode())
            .putString("folders1", lib.serializeFolders())
            .putString("lastUsed1", lib.serializeLastUsed())
            .putString("filmOverrides1", lib.serializeFilmOverrides())
            .apply()
    }

    /** grid · row · list: how the Looks tray lays out the folders. */
    /** 1.5.90 (Tom): subfolders in the shoot screen's Looks menu; off = each top-level folder is one set of looks. */
    var looksSubfolders: Boolean
        get() = prefs.getBoolean("looksSubfolders", false)
        set(v) = prefs.edit().putBoolean("looksSubfolders", v).apply()
    /** 1.5.103 (Tom picked mockup C): the film strip is the default for everyone once (new key; the old "looksLayout" is left behind). */
    var looksLayout: String
        get() = prefs.getString("looksLayout2", "strip")?.takeIf { it in LOOKS_LAYOUTS } ?: "strip"
        set(v) = prefs.edit().putString("looksLayout2", v).apply()
    /** 1.5.103: what a look tile shows: "photo" (the look on the preview photo) or "canister" (a drawn film canister). */
    var lookTiles: String
        get() = prefs.getString("lookTiles", "photo")?.takeIf { it == "photo" || it == "canister" } ?: "photo"
        set(v) = prefs.edit().putString("lookTiles", v).apply()
    /**
     * 1.5.103: the film strip's set (LookTypes.TYPES) and light filter (LookTypes.ANY / DAY / TUNGSTEN).
     * 1.5.106 (Tom): its view (types · base · favourites · recent, LookTypes.VIEWS); photo and video each remember their own
     * view, set and light, like the other photo/video settings.
     */
    private fun stripKey(k: String, video: Boolean = videoOn) = if (video) k + "_v" else k
    /** 1.5.108 (Tom): smart views (saved filters), shared by photo and video. */
    var smartViews: List<SmartView>
        get() = StripViews.parseSmart(prefs.getString("smartViews", null))
        set(v) = prefs.edit().putString("smartViews", StripViews.serializeSmart(v)).apply()
    /** 1.5.108 (Tom): the swipe views of photo or video, in order, each on or off (StripViews.effective keeps it current). */
    fun viewItems(lib: LookLibrary, video: Boolean = videoOn): List<StripViews.Item> =
        StripViews.effective(StripViews.parseOrder(prefs.getString(stripKey("stripViews", video), null)), lib, smartViews)
    fun setViewItems(items: List<StripViews.Item>, video: Boolean = videoOn) =
        prefs.edit().putString(stripKey("stripViews", video), StripViews.serializeOrder(items)).apply()
    /** 1.5.120 (Tom): how views order their looks: the standard chain (Settings › Swipe views) and each view's dragged order. */
    var viewOrdering: StripViews.Ordering
        get() = StripViews.Ordering(StripViews.Chain.parse(prefs.getString("viewChain", null)), StripViews.Ordering.parseCustom(prefs.getString("viewCustomOrder", null)))
        set(v) = prefs.edit().putString("viewChain", v.chain.serialize()).putString("viewCustomOrder", v.serializeCustom()).apply()
    var stripView: String
        get() = prefs.getString(stripKey("stripView"), LookTypes.VIEW_TYPES)?.takeIf { it in LookTypes.VIEWS || it.startsWith(LookTypes.VIEW_FOLDER) || it.startsWith(StripViews.SMART) } ?: LookTypes.VIEW_TYPES
        set(v) = prefs.edit().putString(stripKey("stripView"), v).apply()
    var stripSet: String
        get() = prefs.getString(stripKey("stripSet"), LookTypes.ANY)?.takeIf { it in LookTypes.TYPES } ?: LookTypes.ANY
        set(v) = prefs.edit().putString(stripKey("stripSet"), v).apply()
    var stripLight: String
        get() = prefs.getString(stripKey("stripLight"), LookTypes.ANY)?.takeIf { it == LookTypes.DAY || it == LookTypes.TUNGSTEN } ?: LookTypes.ANY
        set(v) = prefs.edit().putString(stripKey("stripLight"), v).apply()
    /** 1.5.107 (Tom): colour / black-and-white filter of the strip (LookTypes.ANY, CHROMA_COLOUR, CHROMA_BW), per photo/video. */
    var stripChroma: String
        get() = prefs.getString(stripKey("stripChroma"), LookTypes.ANY)?.takeIf { it == LookTypes.CHROMA_COLOUR || it == LookTypes.CHROMA_BW } ?: LookTypes.ANY
        set(v) = prefs.edit().putString(stripKey("stripChroma"), v).apply()
    /** 1.5.104 (Tom): the film strip's set as a compact grid instead of the carousel. */
    var stripGrid: Boolean
        get() = prefs.getBoolean("stripGrid", false)
        set(v) = prefs.edit().putBoolean("stripGrid", v).apply()

    /** Looks per page in the tray (0.9.3): grid rows 1-3, cards across 3-6 (grid and row), list rows 3-8. */
    var looksGridRows: Int
        get() = LooksDensity.gridRows(prefs.getInt("looksGridRows", LooksDensity.DEF_GRID_ROWS))
        set(v) = prefs.edit().putInt("looksGridRows", LooksDensity.gridRows(v)).apply()
    var looksGridCols: Int
        get() = LooksDensity.gridCols(prefs.getInt("looksGridCols", LooksDensity.DEF_GRID_COLS))
        set(v) = prefs.edit().putInt("looksGridCols", LooksDensity.gridCols(v)).apply()
    var looksListRows: Int
        get() = LooksDensity.listRows(prefs.getInt("looksListRows", LooksDensity.DEF_LIST_ROWS))
        set(v) = prefs.edit().putInt("looksListRows", LooksDensity.listRows(v)).apply()

    // ---------- flash (1.2.0) ----------

    /** Photo flash: off · auto · on · torch. */
    var flash: String
        get() = choice("flash", "off", FLASH_MODES)
        set(v) = prefs.edit().putString("flash", v).apply()
    /** 1.5.26 (Tom): front camera's screen flash: off · auto · on. */
    var screenFlash: String
        get() = choice("screenFlash", "off", FLASH_MODES)  // 1.5.39: Torch was dropped on read
        set(v) = prefs.edit().putString("screenFlash", v).apply()
    /** Video light (the flash as a steady torch). */
    /** 1.5.14: with flash Auto/On, a tap fires the metering pre-flash and holds its reading for the shot. */
    /** 1.5.144: flash photos get the flash's white balance whatever the look's / WB menu's (default on). */
    var flashWbOverLook: Boolean
        get() = prefs.getBoolean("flashWbOverLook", true)
        set(v) = prefs.edit().putBoolean("flashWbOverLook", v).apply()
    var tapPreflash: Boolean
        get() = prefs.getBoolean("tapPreflash", true)
        set(v) = prefs.edit().putBoolean("tapPreflash", v).apply()
    /** 1.5.75: front camera video light = the lit screen. */
    var videoScreenLight: Boolean
        get() = prefs.getBoolean("videoScreenLight", false)
        set(v) = prefs.edit().putBoolean("videoScreenLight", v).apply()
    var videoTorch: Boolean
        get() = prefs.getBoolean("videoTorch", false)
        set(v) = prefs.edit().putBoolean("videoTorch", v).apply()

    // ---------- video (1.1) ----------

    /** The shoot screen records video instead of taking photos. */
    var videoOn: Boolean
        get() = prefs.getBoolean("videoOn", false)
        set(v) = prefs.edit().putBoolean("videoOn", v).apply()
    /** Chosen mode id (VideoMode.id), resolved against what the camera offers. */
    var videoMode: String?
        get() = prefs.getString("videoMode", null)
        set(v) = prefs.edit().putString("videoMode", v).apply()
    /** hevc · avc */
    var videoCodec: String
        get() = choice("videoCodec", "hevc", listOf("hevc", "avc"))
        set(v) = prefs.edit().putString("videoCodec", v).apply()
    var videoQuality: String
        get() = choice("videoQuality", "high", VideoPlan.QUALITIES.map { it.first })
        set(v) = prefs.edit().putString("videoQuality", v).apply()
    var videoAudio: Boolean
        get() = prefs.getBoolean("videoAudio", true)
        set(v) = prefs.edit().putBoolean("videoAudio", v).apply()
    /** 1.5.124: "gyro" = Safelight's own gyro stabilisation, "phone" = the camera's. */
    var stabMode: String
        get() = prefs.getString("stabMode", "gyro") ?: "gyro"
        set(v) = prefs.edit().putString("stabMode", v).apply()
    var videoStab: Boolean
        get() = prefs.getBoolean("videoStab", true)
        set(v) = prefs.edit().putBoolean("videoStab", v).apply()
    /** The camera's own noise reduction in video: off · std (fast) · high (best the camera has; may cost frame rate). */
    var videoNr: String
        get() = choice("videoNr", "std", listOf("off", "std", "high"))
        set(v) = prefs.edit().putString("videoNr", v).apply()
    /** The look's film grain is drawn into video too. Off = cleaner picture and an easier job for the encoder. */
    /** 1.5.27: record a RAW video negative (log, developed later) instead of video with the look baked in. */
    var videoNegative: Boolean
        get() = prefs.getBoolean("videoNegative", false)
        set(v) = prefs.edit().putBoolean("videoNegative", v).apply()
    var videoGrain: Boolean
        get() = prefs.getBoolean("videoGrain", true)
        set(v) = prefs.edit().putBoolean("videoGrain", v).apply()
    /** Auto shutter speed in video: "angle" = twice the frame rate, ISO follows · "phone" = the phone's own choice. */
    var videoShutter: String
        get() = choice("videoShutter", "angle", listOf("angle", "phone"))
        set(v) = prefs.edit().putString("videoShutter", v).apply()
    /** Mains light frequency for flicker-free shutter speeds: 50 · 60 · 0 (ignore). Guessed from the phone's country. */
    var videoMains: Int
        get() = prefs.getInt("videoMains", VideoPlan.mainsFor(java.util.Locale.getDefault().country))
        set(v) = prefs.edit().putInt("videoMains", v).apply()
    /** Stop recording when the phone reports it is about to overheat (its two last warning levels). */
    var videoHeatStop: Boolean
        get() = prefs.getBoolean("videoHeatStop", true)
        set(v) = prefs.edit().putBoolean("videoHeatStop", v).apply()
    /** High-speed clips play slowed down to 30 fps. */
    var videoSlowMo: Boolean
        get() = prefs.getBoolean("videoSlowMo", true)
        set(v) = prefs.edit().putBoolean("videoSlowMo", v).apply()

    // ---------- controls ----------

    /** Action of a swipe direction; values stored by older versions (menu ids) stay valid, unknown ones fall back to the default. */
    fun dpad(dir: Char): String = Controls.migrate(prefs.getString("dpad_$dir", null), Controls.DEFAULT_DPAD.getValue(dir))
    fun setDpad(dir: Char, action: String) = prefs.edit().putString("dpad_$dir", action).apply()
    var doubleTap: String
        get() = Controls.migrate(prefs.getString("doubleTap", null), Controls.DEFAULT_DOUBLE_TAP)
        set(v) = prefs.edit().putString("doubleTap", v).apply()
    /** Which locks the on-screen lock button toggles: off · both · ae · af. */
    var lockButton: String
        get() = choice("lockButton", Controls.DEFAULT_LOCK_BUTTON, Controls.LOCK_BUTTONS.map { it.first })
        set(v) = prefs.edit().putString("lockButton", v).apply()
    /** What sits right of the shutter: pad (the on-screen d-pad) · lock (the lock button fills the slot). Migrates the 0.9.4/0.9.5 "lockPos" once. */
    var lockSlot: String
        get() {
            if (!prefs.contains("lockSlot")) {
                val v = Controls.migrateLockSlot(prefs.getString("lockPos", null), onScreenPad)
                prefs.edit().putString("lockSlot", v).apply()
                return v
            }
            return choice("lockSlot", Controls.DEFAULT_LOCK_SLOT, Controls.LOCK_SLOTS.map { it.first })
        }
        set(v) = prefs.edit().putString("lockSlot", v).apply()
    /** Swap sides: d-pad left of the shutter, lock on the right (only when both are shown). */
    var lockSwap: Boolean
        get() = prefs.getBoolean("lockSwap", false)
        set(v) = prefs.edit().putBoolean("lockSwap", v).apply()
    var pinned: List<String>
        get() = (prefs.getString("pinned", "ev,shutter,iso") ?: "").split(',').filter { it in Controls.PINNABLE.map { p -> p.first } }.take(3)
        set(v) = prefs.edit().putString("pinned", v.joinToString(",")).apply()
    var haptics: Boolean
        get() = prefs.getBoolean("haptics", true)
        set(v) = prefs.edit().putBoolean("haptics", v).apply()
    /** 1.5.141 (Tom): a click and/or a buzz the moment the shutter actually takes the photo; each on its own. */
    var shutterSound: Boolean
        get() = prefs.getBoolean("shutterSound", false)
        set(v) = prefs.edit().putBoolean("shutterSound", v).apply()
    var shutterVibrate: Boolean
        get() = prefs.getBoolean("shutterVibrate", true)
        set(v) = prefs.edit().putBoolean("shutterVibrate", v).apply()
    var onScreenPad: Boolean
        get() = prefs.getBoolean("onScreenPad", false)
        set(v) = prefs.edit().putBoolean("onScreenPad", v).apply()

    // ---------- camera modes (0.9) ----------

    private fun choice(key: String, def: String, allowed: Collection<String>): String =
        prefs.getString(key, def)?.takeIf { it in allowed } ?: def
    private fun intChoice(key: String, def: Int, allowed: Collection<Int>): Int =
        prefs.getInt(key, def).takeIf { it in allowed } ?: def

    /** single · continuous · manual */
    var focusMode: String
        get() = choice("focusMode", "continuous", listOf("single", "continuous", "manual"))
        set(v) = prefs.edit().putString("focusMode", v).apply()
    /** Manual-focus slider position, 0..100 (see FocusScale). */
    var focusPos: Int
        get() = prefs.getInt("focusPos", 70).coerceIn(0, 100)
        set(v) = prefs.edit().putInt("focusPos", v.coerceIn(0, 100)).apply()
    var peaking: Boolean
        get() = prefs.getBoolean("peaking", true)
        set(v) = prefs.edit().putBoolean("peaking", v).apply()
    /** average · centre · spot */
    var metering: String
        get() = choice("metering", "average", listOf("average", "centre", "spot"))
        set(v) = prefs.edit().putString("metering", v).apply()
    /** single · burst · timer · night */
    var drive: String
        get() = choice("drive", "single", DRIVES)
        set(v) = prefs.edit().putString("drive", v).apply()
    /** 1.5.45: Creative modes (own menu): off · nd · multi · hdr. Overrides the drive mode while on (photo only). */
    /** The creative mode (one at a time: Creative.MODE_IDS). 1.5.74: a filter stored here by 1.5.72/73 moves to [filters]. */
    var creative: String
        get() {
            val v = prefs.getString("creative", "off") ?: "off"
            if (Creative.isFilter(v)) { setFilter(v, true); prefs.edit().putString("creative", "off").apply(); return "off" }
            return v.takeIf { it in Creative.MODE_IDS } ?: "off"
        }
        set(v) {
            if (Creative.isFilter(v)) { setFilter(v, true); return }
            prefs.edit().putString("creative", v.takeIf { it in Creative.MODE_IDS } ?: "off").apply()
        }
    /** 1.5.74 (Tom): filters that are on (GND, bloom, mist), each on its own, stacking with the mode. */
    val filters: List<String>
        get() = (prefs.getString("creativeFilters", "") ?: "").split(',').filter { it in Creative.FILTER_IDS }.let { on ->
            // 1.5.83: bloom / mist saved with the active look (or the Q menu's change on top of it) win over the own setting.
            Creative.FILTER_IDS.filter { id -> lookFilterOn(id) ?: (id in on) }
        }
    fun filterOn(id: String) = id in filters
    fun setFilter(id: String, on: Boolean) {
        if (id in lookProc) { sessOn[id] = on; return }
        val now = filters.toMutableSet().apply { if (on) add(id) else remove(id) }
        prefs.edit().putString("creativeFilters", Creative.FILTER_IDS.filter { it in now }.joinToString(",")).apply()
    }
    var ndStops: Int
        get() = intChoice("ndStops", 3, Creative.ND_STOPS)
        set(v) = prefs.edit().putInt("ndStops", v).apply()
    var multiFrames: Int
        get() = intChoice("multiFrames", 2, Creative.MULTI_FRAMES)
        set(v) = prefs.edit().putInt("multiFrames", v).apply()
    var multiBlend: String
        get() = choice("multiBlend", "add", Creative.BLEND_IDS)
        set(v) = prefs.edit().putString("multiBlend", v).apply()
    var multiBalance: Int
        get() = intChoice("multiBalance", 0, Creative.BALANCES.map { it.first })
        set(v) = prefs.edit().putInt("multiBalance", v).apply()
    /** 1.5.47: multiple-exposure ghost opacity over the preview, %. */
    // 1.5.48 Graduated ND: strength in stops (×10 kept as int), line angle (°), centre (0..1, portrait frame), softness %.
    var gnd: Gnd
        get() = Gnd(prefs.getFloat("gndStops", 2f).coerceIn(0.5f, 4f), prefs.getFloat("gndAngle", 0f).coerceIn(-90f, 90f),
            prefs.getFloat("gndU", 0.5f).coerceIn(0f, 1f), prefs.getFloat("gndV", 0.45f).coerceIn(0f, 1f), prefs.getFloat("gndSoft", 20f).coerceIn(0f, 100f))
        set(g) = prefs.edit().putFloat("gndStops", g.stops).putFloat("gndAngle", g.angle).putFloat("gndU", g.cu).putFloat("gndV", g.cv).putFloat("gndSoft", g.soft).apply()
    /** 1.5.72: bloom and mist filters: strength % and size (index into Diffuse.BLOOM_SIZES / MIST_SIZES). */
    var bloom: Diffuse
        get() = Diffuse("bloom", lookStrength("bloom", prefs.getInt("bloomStrength", 40)).coerceIn(0, 100) / 100f, prefs.getInt("bloomSize", 1).coerceIn(0, 2))
        set(d) { prefs.edit().putInt("bloomSize", d.size).apply(); setStrength("bloom", Math.round(d.strength * 100)) }
    var mist: Diffuse
        get() = Diffuse("mist", lookStrength("mist", prefs.getInt("mistStrength", 35)).coerceIn(0, 100) / 100f, prefs.getInt("mistSize", 1).coerceIn(0, 2))
        set(d) { prefs.edit().putInt("mistSize", d.size).apply(); setStrength("mist", Math.round(d.strength * 100)) }
    /** 1.5.181: the Infrared filter: which film ([FilmResponse.FILTER_KINDS]) and its strength in %. */
    var irKind: Int
        get() = intChoice("irKind", FilmResponse.AERO, FilmResponse.FILTER_KINDS.map { it.first })
        set(v) = prefs.edit().putInt("irKind", v).apply()
    var irStrength: Int
        get() = prefs.getInt("irStrength", 100).coerceIn(0, 100)
        set(v) = prefs.edit().putInt("irStrength", v.coerceIn(0, 100)).apply()
    /** [look] with the Infrared filter on it when it is on; it takes the place of the look's own film response. */
    fun withInfrared(look: Look): Look = if (filterOn("ir")) look.copy(response = irKind, responseAmt = irStrength / 100f) else look
    fun irSummary() = "$irStrength % · " + FilmResponse.FILTER_KINDS.first { it.first == irKind }.second
    private fun lookStrength(id: String, own: Int): Int = if (id in lookProc) sessStrength[id] ?: lookProc[id]!!.takeIf { it > 0 } ?: own else own
    private fun setStrength(id: String, v: Int) { if (id in lookProc) sessStrength[id] = v else prefs.edit().putInt(id + "Strength", v).apply() }
    private fun lookFilterOn(id: String): Boolean? = if (id in lookProc) sessOn[id] ?: (lookProc[id]!! > 0) else null
    /** 1.5.83: the active look sets this filter and nothing on the shoot screen has changed it since (Q tile dot). */
    fun filterFromLook(id: String) = id in lookProc && sessOn[id] == null && sessStrength[id] == null
    /** 1.5.83: Film grain type: the look's own when it saves one ([Recipe.grainType]), else Settings › Photo › Film grain. */
    fun crystalGrain(r: Recipe): Boolean = if (r.grainType >= 0) r.grainType == 1 else prefs.getBoolean("crystalGrain", false)
    /** 1.5.186: photos wait for "Develop now" on the shoot screen instead of being developed right away. */
    var developLater: Boolean
        get() = prefs.getBoolean("developLater", false)
        set(v) = prefs.edit().putBoolean("developLater", v).apply()
    // 1.5.203 (Tom: "a new section somewhere that holds a few battery saving measures", off by default): Settings › App.
    /** The live picture drops to 15 frames a second while the phone reports severe heat. */
    var slowWhenHot: Boolean
        get() = prefs.getBoolean("slowWhenHot", false)
        set(v) = prefs.edit().putBoolean("slowWhenHot", v).apply()
    /** The live picture isn't cleaned of noise. */
    var viewNoNr: Boolean
        get() = prefs.getBoolean("viewNoNr", false)
        set(v) = prefs.edit().putBoolean("viewNoNr", v).apply()
    /** Seconds without use until the camera pauses. */
    var restAfter: Int
        get() = prefs.getInt("restAfter", 120).takeIf { it in RESTS } ?: 120
        set(v) = prefs.edit().putInt("restAfter", v).apply()
    /** 1.5.49: minimum (slowest) auto shutter speed, ns; 0 = Auto. */
    var minShutter: Long
        get() = prefs.getLong("minShutter", 0L).takeIf { v -> MIN_SHUTTERS.any { it.second == v } } ?: 0L
        set(v) = prefs.edit().putLong("minShutter", v).apply()
    var ghostAlpha: Int
        get() = prefs.getInt("ghostAlpha", 45).coerceIn(10, 90)
        set(v) = prefs.edit().putInt("ghostAlpha", v.coerceIn(10, 90)).apply()
    var hdrFrames: Int
        get() = intChoice("hdrFrames", 3, Creative.HDR_FRAMES)
        set(v) = prefs.edit().putInt("hdrFrames", v).apply()
    var hdrSpread: Int
        get() = intChoice("hdrSpread", 2, Creative.HDR_SPREADS)
        set(v) = prefs.edit().putInt("hdrSpread", v).apply()
    /** 1.5.46 Live composite: time per frame (ns) and Lighten / Add. */
    var lcShutter: Long
        get() = prefs.getLong("lcShutter", 1_000_000_000L).takeIf { it in Creative.LC_SHUTTERS } ?: 1_000_000_000L
        set(v) = prefs.edit().putLong("lcShutter", v).apply()
    var lcBlend: String
        get() = choice("lcBlend", "lighten", Creative.LC_BLEND_IDS)
        set(v) = prefs.edit().putString("lcBlend", v).apply()
    /** 1.5.46 Focus stack: frames and step width. */
    var fsSteps: Int
        get() = intChoice("fsSteps", 8, Creative.FS_STEPS)
        set(v) = prefs.edit().putInt("fsSteps", v).apply()
    /** 1.5.64: focus stack range on the ruler, 0 = closest focus … 1 = infinity. */
    var fsNear: Float
        get() = prefs.getFloat("fsNear", 0f).coerceIn(0f, 1f)
        set(v) = prefs.edit().putFloat("fsNear", v.coerceIn(0f, 1f)).apply()
    var fsFar: Float
        get() = prefs.getFloat("fsFar", 1f).coerceIn(0f, 1f)
        set(v) = prefs.edit().putFloat("fsFar", v.coerceIn(0f, 1f)).apply()
    /** Night mode (1.1): frames merged per press. */
    var nightFrames: Int
        get() = intChoice("nightFrames", 8, NIGHT_FRAMES)
        set(v) = prefs.edit().putInt("nightFrames", v).apply()
    /** Night mode: keep every single frame (DNG with RAW, else JPEG) in Documents/Safelight/Night. */
    var nightKeepFrames: Boolean
        get() = prefs.getBoolean("nightKeepFrames", true)
        set(v) = prefs.edit().putBoolean("nightKeepFrames", v).apply()
    /** Night mode: which JPEG goes to the gallery (Pictures/Safelight): film · phone. The other goes with the frames. */
    var nightGallery: String
        get() = choice("nightGallery", "film", listOf("film", "phone"))
        set(v) = prefs.edit().putString("nightGallery", v).apply()
    var burstCount: Int
        get() = intChoice("burstCount", 10, listOf(5, 10, 20))
        set(v) = prefs.edit().putInt("burstCount", v).apply()
    var timerSec: Int
        get() = intChoice("timerSec", 2, listOf(2, 10))
        set(v) = prefs.edit().putInt("timerSec", v).apply()
    /** One of Frames.RATIOS ("4:3" = the whole frame). */
    var frame: String
        get() = choice("frame", "4:3", Frames.RATIOS.map { it.first })
        set(v) = prefs.edit().putString("frame", v).apply()
    /** off, or the composition guide being shown (Guides.ALL). */
    var grid: String
        get() = prefs.getString("grid", "off")?.takeIf { it == "off" || Guides.isGuide(it) } ?: "off"
        set(v) = prefs.edit().putString("grid", v).apply()
    var level: Boolean
        get() = prefs.getBoolean("level", false)
        set(v) = prefs.edit().putBoolean("level", v).apply()
    var histogram: Boolean
        get() = prefs.getBoolean("histogram", false)
        set(v) = prefs.edit().putBoolean("histogram", v).apply()
    var clipping: Boolean
        get() = prefs.getBoolean("clipping", false)
        set(v) = prefs.edit().putBoolean("clipping", v).apply()
    var badges: Boolean
        get() = prefs.getBoolean("badges", true)
        set(v) = prefs.edit().putBoolean("badges", v).apply()


    // ---------- Safelight 1.0 ----------

    /** The five boxes: top bar 1/2/3, L and R beside the shutter. Migrated once from the 0.9 pinned / lock / pad prefs. */
    var boxes: List<String>
        get() {
            Boxes.decode(prefs.getString("boxes1", null))?.let { b ->
                // 1.0.5: the cycling lock is the new default for the plain AE/AF lock box (once).
                if (!prefs.getBoolean("cycle1", false)) {
                    val m = b.map { if (it == "lock") "cycle" else it }
                    prefs.edit().putBoolean("cycle1", true).putString("boxes1", Boxes.encode(m)).apply()
                    return m
                }
                return b
            }
            val m = if (prefs.contains("pinned") || prefs.contains("lockButton") || prefs.contains("onScreenPad"))
                Boxes.migrate(pinned, lockButton, lockSlot, lockSwap, onScreenPad) else Boxes.DEFAULT
            prefs.edit().putString("boxes1", Boxes.encode(m)).apply()
            return m
        }
        set(v) = prefs.edit().putString("boxes1", Boxes.encode(v)).apply()
    /** The video screen has its own five boxes (1.1.2); they start from the photo ones. */
    var boxesVideo: List<String>
        get() = Boxes.decode(prefs.getString("boxesVideo1", null)) ?: Boxes.defaultVideo(boxes)
        set(v) = prefs.edit().putString("boxesVideo1", Boxes.encode(v)).apply()
    fun boxesFor(video: Boolean) = if (video) boxesVideo else boxes
    fun setBoxes(video: Boolean, v: List<String>) { if (video) boxesVideo = v else boxes = v }
    /** The video mode's own quick menu. */
    var quickMenuVideo: List<String>
        get() = QuickMenu.decode(prefs.getString("quickMenuVideo", null), video = true)
        set(v) = prefs.edit().putString("quickMenuVideo", QuickMenu.encode(QuickMenu.decode(QuickMenu.encode(v), video = true))).apply()
    fun quickMenuFor(video: Boolean) = if (video) quickMenuVideo else quickMenu
    /** 1.5.43 (Tom): a second quick menu (photo and video each), opened by a gesture, box or key set to Quick menu 2. */
    fun quickMenu2For(video: Boolean): List<String> = QuickMenu.decode(prefs.getString(if (video) "quickMenu2Video" else "quickMenu2", null), video, second = true)
    fun setQuickMenu2(video: Boolean, v: List<String>) = prefs.edit().putString(if (video) "quickMenu2Video" else "quickMenu2", QuickMenu.encode(QuickMenu.decode(QuickMenu.encode(v), video, second = true))).apply()
    /** 1.5.47 (Tom): any number of quick menus, each with its own name. Stable numbers (1 is always there); ids quick, quick2, quick3… */
    val quickNums: List<Int>
        get() = (listOf(1) + prefs.getString("quickNums", "1,2").orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 2..99 })
            .distinct().take(Controls.MAX_QUICK)
    private fun setQuickNums(v: List<Int>) { prefs.edit().putString("quickNums", v.distinct().joinToString(",")).apply(); syncControls() }
    fun quickName(k: Int): String = prefs.getString("quickName$k", null)?.takeIf { it.isNotBlank() } ?: Controls.defaultQuickName(k)
    fun setQuickName(k: Int, name: String) { prefs.edit().putString("quickName$k", name.trim().take(24)).apply(); syncControls() }
    /** Adds a quick menu (next free number); null when there are already [Controls.MAX_QUICK]. */
    fun addQuickMenu(): Int? {
        val now = quickNums
        if (now.size >= Controls.MAX_QUICK) return null
        val k = (now.maxOrNull() ?: 1) + 1
        setQuickNums(now + k)
        return k
    }
    /** Removes quick menu [k] (not 1) with its tiles and name; gestures and boxes that opened it then do nothing. */
    fun deleteQuickMenu(k: Int) {
        if (k <= 1) return
        prefs.edit().remove(qKey(k, false)).remove(qKey(k, true)).remove("quickName$k").apply()
        setQuickNums(quickNums - k)
    }
    private fun qKey(k: Int, video: Boolean) = when (k) {
        1 -> if (video) "quickMenuVideo" else "quickMenu"
        2 -> if (video) "quickMenu2Video" else "quickMenu2"
        else -> "quickMenu$k" + if (video) "Video" else ""
    }
    fun qMenu(k: Int, video: Boolean): List<String> = when (k) {
        1 -> quickMenuFor(video)
        2 -> quickMenu2For(video)
        else -> QuickMenu.decode(prefs.getString(qKey(k, video), null), video, second = true)
    }
    fun setQMenu(k: Int, video: Boolean, v: List<String>) = when (k) {
        1 -> setQuickMenu(video, v)
        2 -> setQuickMenu2(video, v)
        else -> prefs.edit().putString(qKey(k, video), QuickMenu.encode(QuickMenu.decode(QuickMenu.encode(v), video, second = true))).apply()
    }
    /** Controls' action lists (gestures, d-pad, boxes) follow the quick menus that exist and their names. */
    fun syncControls() { Controls.quickMenus = quickNums.map { Controls.quickId(it) to quickName(it) } }
    init { syncControls() }

    /** 1.2.0, once: Flash goes into the photo quick menu and Light into the video one (in the last slot) if missing. */
    fun migrateFlashTiles() {
        if (prefs.getBoolean("flashMig1", false)) return
        if ("flash" !in quickMenu) quickMenu = quickMenu.dropLast(1) + "flash"
        if ("torch" !in quickMenuVideo) quickMenuVideo = quickMenuVideo.dropLast(1) + "torch"
        prefs.edit().putBoolean("flashMig1", true).apply()
    }
    fun setQuickMenu(video: Boolean, v: List<String>) { if (video) quickMenuVideo = v else quickMenu = v }
    /** The video quick menu opens by itself when switching to video. 1.5.78 (Tom: it popped up): off unless chosen again. */
    var videoQuickAuto: Boolean
        get() = prefs.getBoolean("videoQuickAuto1578", false)
        set(v) = prefs.edit().putBoolean("videoQuickAuto1578", v).apply()
    /** An open menu shrinks the live view into the space above it (else it covers the lower part). */
    var menuFit: Boolean
        get() = prefs.getBoolean("menuFit", true)
        set(v) = prefs.edit().putBoolean("menuFit", v).apply()
    /** Small Photo / Video switch in the top bar, beside the flip button. */
    var modeSwitchTop: Boolean
        get() = prefs.getBoolean("modeSwitchTop", true)
        set(v) = prefs.edit().putBoolean("modeSwitchTop", v).apply()
    /** Focus point size, 1 (smallest) … 5, like the rear dial on a Fuji. */
    var afSize: Int
        get() = prefs.getInt("afSize", 3).coerceIn(1, AF_SIZES.size)
        set(v) = prefs.edit().putInt("afSize", v.coerceIn(1, AF_SIZES.size)).apply()
    /** Action of a long press on the preview. */
    /** 1.5.43 (Tom): each two-finger swipe direction (u r d l, as the phone is held) has its own action. Defaults (swapped in 1.5.205, Tom): up/down = flip, sideways = photo ↔ video. */
    fun two(dir: Char): String = Controls.migrate(prefs.getString("two_$dir", null), if (dir == 'l' || dir == 'r') "video" else "flip")
    fun setTwo(dir: Char, action: String) = prefs.edit().putString("two_$dir", action).apply()
    var longPress: String
        get() = Controls.migrate(prefs.getString("longPress", null), "afcentre")
        set(v) = prefs.edit().putString("longPress", v).apply()
    /** slider · ruler · dial */
    var valueStyle: String
        get() = choice("valueStyle", "dial", listOf("slider", "ruler", "dial"))
        set(v) = prefs.edit().putString("valueStyle", v).apply()
    var dispViews: List<Set<String>>
        get() = DispViews.decode(prefs.getString("dispViews", null))
        set(v) = prefs.edit().putString("dispViews", DispViews.encode(v)).apply()
    var dispIndex: Int
        get() = prefs.getInt("dispIndex", 0).coerceIn(0, (dispViews.size - 1).coerceAtLeast(0))
        set(v) = prefs.edit().putInt("dispIndex", v).apply()
    /** The composition guide used whenever the grid is on. */
    var guide: String
        get() = prefs.getString("guide", null)?.takeIf { Guides.isGuide(it) } ?: (prefs.getString("grid", null)?.takeIf { Guides.isGuide(it) } ?: "thirds")
        set(v) = prefs.edit().putString("guide", v).apply()
    var guideMirror: Boolean
        get() = prefs.getBoolean("guideMirror", false)
        set(v) = prefs.edit().putBoolean("guideMirror", v).apply()
    /** Colour / B&W set by hand per look id. */
    var lookKinds: Map<String, Boolean>
        get() = LookKinds.decode(prefs.getString("lookKinds", null))
        set(v) = prefs.edit().putString("lookKinds", LookKinds.encode(v)).apply()

    /** Show DISP view [i]: writes the grid / level / histogram / clipping / badges settings. */
    fun applyDispView(i: Int) {
        val v = dispViews
        if (v.isEmpty()) return
        val k = i.mod(v.size)
        dispIndex = k
        val s = v[k]
        grid = if ("grid" in s) guide else "off"
        level = "level" in s; histogram = "histogram" in s; clipping = "clipping" in s; badges = "badges" in s
    }

    // ---------- 0.9.5: face / eye AF, quick menu, reference photos ----------

    /** Follow a detected face with autofocus (Camera2 face detection). */
    var faceAf: Boolean
        get() = prefs.getBoolean("faceAf", true)
        set(v) = prefs.edit().putBoolean("faceAf", v).apply()
    /** Follow the nearest eye of the face (ML Kit landmarks on a downscaled preview frame); needs [faceAf]. */
    var eyeAf: Boolean
        get() = prefs.getBoolean("eyeAf", false)
        set(v) = prefs.edit().putBoolean("eyeAf", v).apply()
    /** The 12 tile ids of the quick menu. */
    var quickMenu: List<String>
        get() = QuickMenu.decode(prefs.getString("quickMenu", null))
        set(v) = prefs.edit().putString("quickMenu", QuickMenu.encode(QuickMenu.decode(QuickMenu.encode(v)))).apply()
    /** Pinned Lab reference photos (sample file names, in pin order). */
    var refPins: List<String>
        get() = RefPins.decode(prefs.getString("refPins", null))
        set(v) = prefs.edit().putString("refPins", RefPins.encode(v)).apply()

    // ---------- Lab samples: the phone's own JPEG of recent shots ----------

    val samplesDir: File get() = File(context.filesDir, "samples").apply { mkdirs() }

    /**
     * 1.5.7: the camera's view (unprocessed frame, as on screen) when the shoot screen last opened Settings or the Lab, for
     * the Lab's "Camera" source. One file, overwritten; not a reference photo.
     */
    val viewfinderFile: File get() = File(File(context.filesDir, "viewfinder").apply { mkdirs() }, "viewfinder_r0.jpg")
    fun saveViewfinder(bmp: android.graphics.Bitmap, sceneEv: Float) {
        val f = viewfinderFile
        val tmp = File(f.path + ".tmp")
        tmp.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
        tmp.renameTo(f)
        val ev = File(f.path + ".ev")
        if (sceneEv.isNaN()) ev.delete() else ev.writeText(sceneEv.toString())
    }

    fun samples(): List<File> = samplesDir.listFiles { f -> f.name.endsWith(".jpg") }?.sortedByDescending { it.name }.orEmpty()

    fun addSample(name: String, bytes: ByteArray, sceneEv: Float = Float.NaN, decode: CamDecode? = null) {
        File(samplesDir, name).writeBytes(bytes)
        if (!sceneEv.isNaN()) File(samplesDir, "$name.ev").writeText(sceneEv.toString())
        if (decode != null) File(samplesDir, "$name.dec").writeText(decode.serialize())
        pruneSamples()
    }

    /** 1.3.7: how to decode a sample: the camera's curve saved beside it, else sRGB (older samples, gallery picks). */
    fun sampleDecode(f: File?): CamDecode = if (!CamDecode.USE_REPORTED) CamDecode.SRGB else
        f?.let { File(it.path + ".dec") }?.takeIf { it.exists() }?.let { CamDecode.parse(it.readText()) } ?: CamDecode.SRGB

    /** The scene brightness a sample was shot at: saved beside it (1.1.7), else from its EXIF (gallery picks), else NaN. */
    fun sampleEv(f: File): Float {
        File(f.path + ".ev").takeIf { it.exists() }?.readText()?.trim()?.toFloatOrNull()?.let { return it }
        return try {
            val ex = androidx.exifinterface.media.ExifInterface(f)
            val t = ex.getAttributeDouble(androidx.exifinterface.media.ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            val iso = ex.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
            val n = ex.getAttributeDouble(androidx.exifinterface.media.ExifInterface.TAG_F_NUMBER, 1.8)
            if (t > 0 && iso > 0) AutoExposure.sceneEv((t * 1e9).toLong(), iso, n.toFloat()) else Float.NaN
        } catch (e: Exception) { Float.NaN }
    }

    /** Keeps the newest [MAX_SAMPLES] unpinned samples; pinned references are never deleted. */
    fun pruneSamples() {
        val all = samples()
        val names = all.map { it.name }
        refPins = RefPins.prune(refPins, names)
        val doomed = RefPins.toDelete(names, refPins, MAX_SAMPLES).toSet()
        all.filter { it.name in doomed }.forEach { it.delete(); File(it.path + ".ev").delete(); File(it.path + ".dec").delete() }
    }

    /** The newest sample, decoded small (for look thumbnails). */
    /** The reference photo last shown in the Lab: look thumbnails use it too. */
    var thumbPhoto: String?
        get() = prefs.getString("thumbPhoto", null)
        set(v) = prefs.edit().putString("thumbPhoto", v).apply()
    /** The Lab's last photo if it still exists, else the first pinned reference, else the latest shot. */
    fun previewPhoto(): File? {
        thumbPhoto?.let { File(samplesDir, it) }?.takeIf { it.exists() }?.let { return it }
        val names = samples().map { it.name }
        return RefPins.defaultPhoto(names, refPins)?.let { File(samplesDir, it) }
    }
    fun sampleThumb(maxSide: Int): Bitmap? = previewPhoto()?.let { thumbOf(it, maxSide) }

    /** [f] decoded small (long side ≈ [maxSide]) and turned upright. */
    fun thumbOf(f: File, maxSide: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= maxSide) s *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply {
            inSampleSize = s
            inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
        }) ?: return null
        // Samples are stored in sensor orientation; the name carries how to turn them upright.
        val rot = Regex("_r(\\d+)").find(f.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val mirror = Regex("_r\\d+m").containsMatchIn(f.name)
        if (rot == 0 && !mirror) return bmp
        val m = android.graphics.Matrix().apply { postRotate(rot.toFloat()); if (mirror) postScale(-1f, 1f) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    companion object {
        private const val START_FAVS_PENDING = "startFavs1557"
        /** 1.5.157: negative, cine, B&W, slide, styled; the tour has a line on each ([MainActivity.startTour]). */
        val START_FAVOURITES = listOf("film:portra400", "CineStill 800T", "Kodak Tri-X 400", "film:kodachrome64", "Golden Haze")
        /** 1.5.93 (Tom): bundled looks on daylight film save Daylight white balance, tungsten/night ones Tungsten. */
        val PACK_UPDATES_1593 = listOf(
            Triple("Kodak ColorPlus 200", "b=gold200;c=-1;h=1;pu=1;fw=-1;ft=1;g=22;ha=10", "b=gold200;c=-1;h=1;pu=1;fw=-1;ft=1;g=22;ha=10;wb=1"),
            Triple("Kodak Pro Image 100", "b=portra160;fw=1;g=12;ha=10", "b=portra160;fw=1;g=12;ha=10;wb=1"),
            Triple("Fuji Pro 160NS", "b=pro400h;pu=-1;ft=-1;g=12;ha=10", "b=pro400h;pu=-1;ft=-1;g=12;ha=10;wb=1"),
            Triple("Fuji Industrial 100", "b=c200;ft=-2;g=12;ha=10", "b=c200;ft=-2;g=12;ha=10;wb=1"),
            Triple("Fuji Natura 1600", "b=xtra400;g=55;gs=1;ha=10", "b=xtra400;g=55;gs=1;ha=10;wb=1"),
            Triple("Lomography 800", "b=ultramax400;pu=1;fw=1;g=36;gs=1;ha=15", "b=ultramax400;pu=1;fw=1;g=36;gs=1;ha=15;wb=1"),
            Triple("Portra 800 push 1", "b=portra800p1;g=45;gs=1;ha=10", "b=portra800p1;g=45;gs=1;ha=10;wb=1"),
            Triple("Portra 800 push 2", "b=portra800p2;g=58;gs=1;ha=10", "b=portra800p2;g=58;gs=1;ha=10;wb=1"),
            Triple("Ektar 100 warm print", "b=ektar100;fw=3;g=10;ha=10", "b=ektar100;fw=3;g=10;ha=10;wb=1"),
            Triple("CineStill 50D", "b=vision50d;g=10;ha=35", "b=vision50d;g=10;ha=35;wb=1"),
            Triple("CineStill 400D", "b=vision250d;pu=1;g=24;ha=40", "b=vision250d;pu=1;g=24;ha=40;wb=1"),
            Triple("Vision3 200T daylight", "b=vision200t;g=14;ha=3", "b=vision200t;g=14;ha=3;wb=1"),
            Triple("Kodak Verita 200D", "b=verita200d;g=16;ha=3", "b=verita200d;g=16;ha=3;wb=1"),
            Triple("Kodachrome 64", "b=kodachrome64;g=10;ha=6", "b=kodachrome64;g=10;ha=6;wb=1"),
            Triple("Fuji Velvia 50", "b=velvia100;h=-3;s=-1;g=6;ha=6", "b=velvia100;h=-3;s=-1;g=6;ha=6;wb=1"),
            Triple("Fuji Provia 100F", "b=provia100f;g=8;ha=6", "b=provia100f;g=8;ha=6;wb=1"),
            Triple("Fuji Astia 100F", "b=provia100f;c=-2;ft=1;g=8;ha=6", "b=provia100f;c=-2;ft=1;g=8;ha=6;wb=1"),
            Triple("Kodak Ektachrome E100", "b=ektachrome100;g=8;ha=6", "b=ektachrome100;g=8;ha=6;wb=1"),
            Triple("Harman Phoenix 200", "b=ektar100;pu=1;fw=2;g=45;gs=1;ha=45", "b=ektar100;pu=1;fw=2;g=45;gs=1;ha=45;wb=1"),
            Triple("LomoChrome Metropolis", "b=pro400h;pu=1;ft=-2;sa=-2;bb=80;g=45;gs=1;m=0.1.3.0.0.0.0.0.-2.0.0.0", "b=pro400h;pu=1;ft=-2;sa=-2;bb=80;g=45;gs=1;m=0.1.3.0.0.0.0.0.-2.0.0.0;wb=1"),
            Triple("Agfa Vista 200", "b=gold200;h=-1;s=-1;t=-1;fw=-2;ft=4;g=14;ha=10", "b=gold200;h=-1;s=-1;t=-1;fw=-2;ft=4;g=14;ha=10;wb=1"),
            Triple("Fuji Superia 200", "b=xtra400;c=1;h=-1;fw=-1;ft=1;g=14;ha=8", "b=xtra400;c=1;h=-1;fw=-1;ft=1;g=14;ha=8;wb=1"),
            Triple("Fuji Superia 1600", "b=xtra400;c=-1;h=1;fw=-1;g=40;gs=1;ha=12", "b=xtra400;c=-1;h=1;fw=-1;g=40;gs=1;ha=12;wb=1"),
            Triple("Kodak Portra 400 VC", "b=portra400;fw=-1;g=18;ha=8", "b=portra400;fw=-1;g=18;ha=8;wb=1"),
            Triple("Kodak Portra 400 UC", "b=portra400;c=-1;g=18;ha=8", "b=portra400;c=-1;g=18;ha=8;wb=1"),
            Triple("Kodak Ektachrome 100VS", "b=ektachrome100;h=-1;s=-1;w=-1;ft=5;g=6;ha=5", "b=ektachrome100;h=-1;s=-1;w=-1;ft=5;g=6;ha=5;wb=1"),
            Triple("Kodachrome 25", "b=kodachrome64;c=1;fw=-1;ft=-2;g=4;ha=4", "b=kodachrome64;c=1;fw=-1;ft=-2;g=4;ha=4;wb=1"),
            Triple("Kodak Elite Chrome 400", "b=ektachrome100;h=-1;s=-3;fw=-1;ft=3;g=16;ha=6", "b=ektachrome100;h=-1;s=-3;fw=-1;ft=3;g=16;ha=6;wb=1"),
            Triple("Bleach bypass 250D", "b=vision250d;bb=100;g=20;ha=10", "b=vision250d;bb=100;g=20;ha=10;wb=1"),
            Triple("Half bleach Portra 400", "b=portra400;bb=50;g=18;ha=8", "b=portra400;bb=50;g=18;ha=8;wb=1"),
            Triple("Skip bleach Ektar 100", "b=ektar100;bb=70;g=10;ha=8", "b=ektar100;bb=70;g=10;ha=8;wb=1"),
            Triple("Bleach bypass Provia", "b=provia100f;bb=60;g=8;ha=6", "b=provia100f;bb=60;g=8;ha=6;wb=1"),
            Triple("Impossible 500T", "b=vision500t;g=26;ha=60;hi=1;gt=1", "b=vision500t;g=26;ha=60;hi=1;gt=1;wb=4"),
            Triple("Impossible 800", "b=portra800;g=30;ha=45;hi=1;gt=1", "b=portra800;g=30;ha=45;hi=1;gt=1;wb=1"),
            Triple("Night Alley", "b=vision500t;c=1;h=-4;p=1;sa=-2;f=10;ts=5.25;tl=1.15;m=0.0.0.-2.-2.1.1.0.-1.-2.-2.-1;g=14;ha=15;fb=30", "b=vision500t;c=1;h=-4;p=1;sa=-2;f=10;ts=5.25;tl=1.15;m=0.0.0.-2.-2.1.1.0.-1.-2.-2.-1;g=14;ha=15;fb=30;wb=4"),
        )
        /** 1.5.185: looks added to a pack after it shipped: done-once pref, pack file, names. Each also gets its line in [WhatsNew.NEW_LOOKS]. */
        val ADDED_LOOKS = listOf(Triple("packAdd15185", "Safelight-infrared-and-odd-films.txt", listOf("Redscale 3900K")))
        /**
         * 1.5.189 (Tom picked "all four, films first"): looks that imitated a film on a neighbouring stock use that film's own
         * data; their digital corrections go, grain and halation stay. A look you changed keeps your version.
         */
        val PACK_UPDATES_15189 = listOf(
            Triple("Fuji Pro 160NS", "b=pro400h;pu=-1;ft=-1;g=12;ha=10;wb=0", "b=pro160s;g=12;ha=10;wb=0"),
            Triple("Fuji Velvia 50", "b=velvia100;h=-3;s=-1;g=6;ha=6;wb=0", "b=velvia50;g=6;ha=6;wb=0"),
            Triple("Fuji Astia 100F", "b=provia100f;c=-2;ft=1;g=8;ha=6;wb=0", "b=astia100f;g=8;ha=6;wb=0"),
            Triple("Kodak Tri-X 400", "b=doublex;pu=1;h=1;g=32;gs=1", "b=trix400;g=32;gs=1"),
            Triple("Kodak Tri-X 400 push 1600", "b=doublex;pu=2;h=1;g=30;gs=1", "b=trix400;pu=2;g=30;gs=1"),
            Triple("Ilford HP5 Plus 400", "b=doublex;s=1;g=30;gs=1", "b=hp5;g=30;gs=1"),
            Triple("Ilford FP4 Plus 125", "b=doublex;s=-2;pu=-2;g=15", "b=fp4;g=15"),
            Triple("Kodak T-Max 100", "b=doublex;c=1;h=1;g=8", "b=tmax100;g=8"),
            Triple("Ilford Delta 3200", "b=doublex;h=-1;s=-2;pu=-1;g=46;gs=2", "b=delta3200;g=46;gs=2"),
            Triple("Fuji Superia 1600", "b=xtra400;c=-1;h=1;fw=-1;g=40;gs=1;ha=12;wb=0", "b=superia1600;g=40;gs=1;ha=12;wb=0"),
            Triple("Kodak Portra 400 VC", "b=portra400;fw=-1;g=18;ha=8;wb=0", "b=portra400vc;g=18;ha=8;wb=0"),
            Triple("Kodachrome 25", "b=kodachrome64;c=1;fw=-1;ft=-2;g=4;ha=4;wb=0", "b=kodachrome25;g=4;ha=4;wb=0"),
            Triple("Fuji Neopan Acros 100", "b=doublex;h=-1;s=-3;pu=-1;g=8", "b=acros100;g=8"),
        )
        val PACK_UPDATES_1584 = listOf(
            Triple("L · Bleach", "b=vision250d;c=4;h=-1;s=-1;w=-1;sa=-4;g=15;ts=7.12;tl=7.4", "b=vision250d;c=1;h=-1;w=-1;sa=-3;bb=100;g=15;ts=7.12;tl=7.4"),
            Triple("L · Silver", "b=pro400h;h=1;s=1;w=-2;sa=-3;f=7;ts=7.8;tl=7.5;m=0.0.0.0.0.0.0.1.1.0.0.0", "b=pro400h;h=1;s=1;w=-2;sa=-3;bb=40;f=7;ts=7.8;tl=7.5;m=0.0.0.0.0.0.0.1.1.0.0.0"),
            Triple("LomoChrome Metropolis", "b=pro400h;pu=1;ft=-2;sa=-3;g=45;gs=1;m=0.1.3.0.0.0.0.0.-2.0.0.0", "b=pro400h;pu=1;ft=-2;sa=-2;bb=80;g=45;gs=1;m=0.1.3.0.0.0.0.0.-2.0.0.0"),
            Triple("CineStill 800T", "b=vision500t;pu=1;g=32;gs=1;ha=60", "b=vision500t;pu=1;g=32;gs=1;ha=60;wb=4"),
            Triple("Bare 500T", "b=vision500t;g=26;ha=55", "b=vision500t;g=26;ha=55;gt=1;wb=4"),
            Triple("Impossible 500T", "b=vision500t;g=26;ha=60;hi=1", "b=vision500t;g=26;ha=60;hi=1;gt=1"),
            Triple("Impossible 800", "b=portra800;g=30;ha=45;hi=1", "b=portra800;g=30;ha=45;hi=1;gt=1"),
            Triple("Golden Haze", "b=portra400;c=-1;h=-4;p=1;s=1;sa=-1;w=2;f=10;ts=6.15;tl=1.25;m=0.0.-1.-2.-2.-1.0.-1.0.0.-1.-1;mh=0.0.-1.0.1.0.0.0.0.0.0.0;g=8;ha=10", "b=portra400;c=-1;h=-4;p=1;s=1;sa=-1;w=2;f=10;ts=6.15;tl=1.25;m=0.0.-1.-2.-2.-1.0.-1.0.0.-1.-1;mh=0.0.-1.0.1.0.0.0.0.0.0.0;g=8;ha=10;fm=20"),
            Triple("Mist", "b=pro400h;c=-2;h=-3;p=1;s=2;sa=-3;w=-2;f=15;ts=6.15;tl=1.10;g=8", "b=pro400h;c=-2;h=-3;p=1;s=2;sa=-3;w=-2;f=15;ts=6.15;tl=1.10;g=8;fm=30"),
            Triple("Night Alley", "b=vision500t;c=1;h=-4;p=1;sa=-2;f=10;ts=5.25;tl=1.15;m=0.0.0.-2.-2.1.1.0.-1.-2.-2.-1;g=14;ha=15", "b=vision500t;c=1;h=-4;p=1;sa=-2;f=10;ts=5.25;tl=1.15;m=0.0.0.-2.-2.1.1.0.-1.-2.-2.-1;g=14;ha=15;fb=30"),
        )

        /** 1.5.83: bloom / mist values of the active look (only those it saves), and this session's Q menu changes on top. */
        @Volatile var lookProc: Map<String, Int> = emptyMap()
        private val sessOn = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        private val sessStrength = java.util.concurrent.ConcurrentHashMap<String, Int>()
        /** Call when the look changes ([newLook]: another look was picked, which drops the Q menu changes) or is edited. */
        fun setLookProcess(r: Recipe?, newLook: Boolean) {
            val m = HashMap<String, Int>()
            if (r != null) { if (r.bloom >= 0) m["bloom"] = r.bloom; if (r.mist >= 0) m["mist"] = r.mist }
            lookProc = m
            if (newLook) { sessOn.clear(); sessStrength.clear() }
        }

        /** The packs bundled since 1.5.53 (seeded under the old single flag). */
        /** 1.5.205 (Tom): packs filed under "Custom looks", and packs whose folder is a view from the start. A new pack belongs in one of them. */
        const val CUSTOM_LOOKS = "Custom looks"
        val CUSTOM_PACKS = listOf("Safelight-jamtuna-moods.txt", "Safelight-film-pack-3.txt", "Safelight-film-pack-4.txt", "Safelight-bleach-bypass.txt", "Safelight-film-physics.txt")
        val VIEW_PACKS = listOf("Safelight-infrared-and-odd-films.txt", "Safelight-lab-scans.txt")
        val PACKS_1553 = listOf("Safelight-Leica-looks-v3.txt", "Safelight-film-pack-3.txt", "Safelight-film-pack-4.txt")

        val RESTS = listOf(30, 60, 120, 300)
        /** 1.5.49: minimum shutter choices (label, ns); 0 = Auto (the app's own program: 1/60 s, then 1/30 s). */
        val MIN_SHUTTERS: List<Pair<String, Long>> = listOf("Auto" to 0L, "1/1000" to 1_000_000L, "1/500" to 2_000_000L, "1/250" to 4_000_000L,
            "1/125" to 8_000_000L, "1/60" to 16_666_667L, "1/30" to 33_333_333L, "1/15" to 66_666_667L)
        fun minShutterLabel(ns: Long) = MIN_SHUTTERS.firstOrNull { it.second == ns }?.first ?: "Auto"
        val FLASH_MODES = listOf("off", "auto", "on", "torch")
        const val MAX_SAMPLES = 8
        val DRIVES = listOf("single", "burst", "timer", "night")
        val NIGHT_FRAMES = listOf(4, 6, 8, 12)
        /** Half the focus area as a share of the sensor's short side, and the frame's scale on screen, per size. */
        val AF_SIZES = listOf(0.035f to 0.55f, 0.055f to 0.75f, 0.08f to 1f, 0.115f to 1.35f, 0.16f to 1.8f)
        val LOOKS_LAYOUTS = listOf("strip", "grid", "row", "list")
    }
}

/** What the swipes, the double-tap and the pinned bar can do. */
object Controls {
    /** The tray menus (also the titles shown in the tray). */
    /** 1.5.47: the quick menus that exist (id to name), set by Store.syncControls. */
    @Volatile var quickMenus: List<Pair<String, String>> = listOf("quick" to "Quick menu 1", "quick2" to "Quick menu 2")
    const val MAX_QUICK = 9
    fun quickId(k: Int) = if (k == 1) "quick" else "quick$k"
    /** "quick" → 1, "quick3" → 3, anything else → null. */
    fun quickNum(id: String?): Int? = when {
        id == "quick" -> 1
        id != null && id.startsWith("quick") -> id.removePrefix("quick").toIntOrNull()?.takeIf { it >= 2 }
        else -> null
    }
    fun isQuick(id: String?) = quickMenus.any { it.first == id }
    fun defaultQuickName(k: Int) = "Quick menu $k"
    fun quickName(id: String) = quickMenus.firstOrNull { it.first == id }?.second ?: quickNum(id)?.let { defaultQuickName(it) } ?: id

    private val STATIC_MENUS = listOf("looks" to "Looks", "recipe" to "Recipe", "wb" to "White balance", "exp" to "Exposure", "base" to "Base",
        "focus" to "Focus & metering", "drive" to "Drive", "creative" to "Creative modes", "frame" to "Frame", "display" to "Display", "format" to "Format", "none" to "Nothing")
    val DEFAULT_DPAD = mapOf('u' to "quick", 'r' to "wb", 'l' to "looks", 'd' to "exp")
    const val DEFAULT_DOUBLE_TAP = "compare"

    class Action(val id: String, val label: String, val group: String)

    /** One list for the double tap and every d-pad direction, in picker order. Menu ids are the same as in 0.9.3, so stored values keep working. */
    val MENUS: List<Pair<String, String>> get() = quickMenus + STATIC_MENUS
    val ACTIONS: List<Action> get() = quickMenus.map { Action(it.first, it.second, "Menus") } + STATIC_ACTIONS
    private val STATIC_ACTIONS: List<Action> = listOf(
        Action("looks", "Looks", "Menus"), Action("exp", "Exposure", "Menus"), Action("wb", "White balance", "Menus"),
        Action("focus", "Focus & metering", "Menus"), Action("drive", "Drive", "Menus"), Action("creative", "Creative modes", "Menus"), Action("frame", "Frame", "Menus"),
        Action("display", "Display", "Menus"), Action("format", "Format", "Menus"), Action("recipe", "Recipe", "Menus"), Action("base", "Base", "Menus"),
        Action("lockcycle", "Cycle AE / AF / both / off", "Camera"), Action("lock", "AE + AF lock", "Camera"), Action("ael", "AE lock", "Camera"), Action("afl", "AF lock", "Camera"),
        Action("eyeaf", "Eye AF on/off", "Camera"), Action("faceaf", "Face AF on/off", "Camera"), Action("flip", "Flip camera", "Camera"), Action("lens", "Next lens", "Camera"), Action("timer", "Self-timer on/off", "Camera"), Action("raw", "RAW on/off", "Camera"), Action("flash", "Flash (next mode)", "Camera"), Action("torch", "Video light on/off", "Camera"),
        Action("video", "Photo ↔ Video", "Camera"), Action("vformat", "Video format (next)", "Camera"),
        Action("next", "Next look", "Looks"), Action("prev", "Previous look", "Looks"), Action("nexttype", "Next film type", "Looks"), Action("prevtype", "Previous film type", "Looks"), Action("nolook", "No look ↔ last look", "Looks"),
        Action("compare", "Hold to compare", "Looks"),
        Action("grid", "Grid", "Display"), Action("level", "Level", "Display"), Action("histogram", "Histogram", "Display"),
        Action("clipping", "Clipping", "Display"), Action("peaking", "Focus peaking", "Display"),
        Action("afcentre", "Recentre AF", "Camera"), Action("afbigger", "AF point bigger", "Camera"), Action("afsmaller", "AF point smaller", "Camera"),
        Action("afsize", "AF point size (cycle)", "Camera"), Action("disp", "DISP (next view)", "Display"),
        Action("lab", "Open the Look editor", "Other"), Action("reset", "Reset recipe tweaks", "Other"), Action("none", "Nothing", "Other"),
    )
    val GROUPS: List<String> get() = ACTIONS.map { it.group }.distinct()
    private val MENU_IDS = setOf("looks", "recipe", "wb", "exp", "base", "focus", "drive", "creative", "frame", "display", "format")

    fun isMenu(id: String) = id in MENU_IDS || isQuick(id)
    fun isAction(id: String?) = ACTIONS.any { it.id == id }
    fun actionName(id: String) = ACTIONS.firstOrNull { it.id == id }?.label ?: "Nothing"
    /** A stored value from any older version → a valid action id ([fallback] when it is unknown). */
    fun migrate(stored: String?, fallback: String) = if (isAction(stored)) stored!! else fallback
    fun menuName(id: String) = MENUS.firstOrNull { it.first == id }?.second ?: actionName(id)

    val LOCK_BUTTONS = listOf("off" to "Off", "both" to "AE + AF", "ae" to "AE only", "af" to "AF only")
    const val DEFAULT_LOCK_BUTTON = "both"
    val LOCK_SLOTS = listOf("pad" to "D-pad", "lock" to "Lock button")
    const val DEFAULT_LOCK_SLOT = "pad"
    /** 0.9.4/0.9.5 "lockPos" (shutter · pad) → the slot right of the shutter: "lock" only for the old d-pad-slot with the on-screen d-pad off. */
    fun migrateLockSlot(oldPos: String?, padEnabled: Boolean) = if (oldPos == "pad" && !padEnabled) "lock" else DEFAULT_LOCK_SLOT
    /** Label on the lock button. */
    fun lockLabel(mode: String) = when (mode) { "ae" -> "AE"; "af" -> "AF"; else -> "AE·AF" }

    val PINNABLE = listOf("ev" to "Exposure", "shutter" to "Shutter", "iso" to "ISO", "wb" to "White balance", "look" to "Look", "strength" to "Strength",
        "ael" to "AE lock", "afl" to "AF lock")
}

/** Paging of one folder in the Looks tray: the grid fills column by column and stops at the folder's end. */
object LooksPaging {
    /** Columns needed to show [count] looks in [rows] rows. */
    fun columns(count: Int, rows: Int): Int = if (count <= 0) 0 else (count + rows - 1) / rows.coerceAtLeast(1)
    /** The looks of column [col] (0-based), given as index range into the folder. */
    fun column(count: Int, rows: Int, col: Int): IntRange = (col * rows).coerceAtMost(count) until ((col + 1) * rows).coerceAtMost(count)
    /** Card width so that [cols] cards fit across [trayW] with [gap] between them. */
    fun cardWidth(trayW: Int, gap: Int, cols: Int) = (trayW - gap * (cols - 1)) / cols.coerceAtLeast(1)
    /** Index of the folder to show first: the one holding the active look, else the first. */
    fun initialFolder(folderIds: List<String>, holdsActive: (String) -> Boolean): Int = folderIds.indexOfFirst(holdsActive).coerceAtLeast(0)
}

/** What sits left and right of the shutter (the gallery thumbnail is always at the far left). */
object BottomRow {
    enum class Slot { NONE, PAD, LOCK }
    data class Layout(val left: Slot, val right: Slot) {
        val bothShown get() = left != Slot.NONE && right != Slot.NONE
    }
    /** [lockMode] off/both/ae/af, [rightSlot] "pad" or "lock", [swap] pad left / lock right, [padEnabled] the on-screen d-pad switch. */
    fun decide(lockMode: String, rightSlot: String, swap: Boolean, padEnabled: Boolean): Layout {
        val lock = lockMode != "off"
        if (!lock) return Layout(Slot.NONE, if (padEnabled) Slot.PAD else Slot.NONE)
        if (rightSlot == "lock") return Layout(Slot.NONE, Slot.LOCK)
        if (!padEnabled) return Layout(Slot.LOCK, Slot.NONE)
        return if (swap) Layout(Slot.PAD, Slot.LOCK) else Layout(Slot.LOCK, Slot.PAD)
    }
}
