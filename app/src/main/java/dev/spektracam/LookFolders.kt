package dev.spektracam

/**
 * A folder of looks (0.9.2). Built-ins: `quick` (the quick looks, same order as the C1, C2 … slots), `mine` (every saved look),
 * `film` (the built-in film stocks). Their members are fixed by what they are; [lookIds] only holds the user's manual order.
 * Custom folders hold exactly [lookIds]; a look can be in several folders.
 *
 * Subfolders (1.2.1): a custom folder can sit inside another custom folder ([parent]); built-ins are always at the top.
 * The order of [LookLibrary.folders] is the order of siblings; a folder's own [lookIds] never include its subfolders' looks.
 */
class LookFolder(
    val id: String,
    var name: String,
    var visible: Boolean = true,
    var sort: String = SORT_MANUAL,
    val lookIds: MutableList<String> = mutableListOf(),
    var parent: String? = null,
) {
    val builtIn get() = id in BUILT_IN

    companion object {
        const val QUICK = "quick"
        const val MINE = "mine"
        const val FILM = "film"
        val BUILT_IN = listOf(QUICK, MINE, FILM)
        const val SORT_MANUAL = "manual"
        const val SORT_NAME = "name"
        const val SORT_STOCK = "stock"
        const val SORT_RECENT = "recent"
        val SORTS = listOf(SORT_MANUAL to "Manual", SORT_NAME to "Name", SORT_STOCK to "Film stock", SORT_RECENT to "Recently used")

        fun builtInName(id: String) = when (id) { QUICK -> "Quick"; MINE -> "All mine"; else -> "Film stocks" }

        /** Folders a library without any stored folders starts with (0.9.1 migration). */
        fun defaults(): MutableList<LookFolder> = BUILT_IN.mapTo(mutableListOf()) { LookFolder(it, builtInName(it)) }

        private fun esc(s: String) = s.replace("|", "/").replace("\n", " ")

        fun serialize(folders: List<LookFolder>): String =
            folders.joinToString("\n") { "${it.id}|${esc(it.name)}|${if (it.visible) 1 else 0}|${it.sort}|${it.lookIds.joinToString(",")}|${it.parent.orEmpty()}" }

        /**
         * Reads stored folders; built-ins that are missing are appended; at least one top-level folder is visible.
         * A parent that is missing, built in, or would make a loop is dropped (the folder goes to the top).
         */
        fun parse(s: String?): MutableList<LookFolder> {
            val out = ArrayList<LookFolder>()
            for (line in s.orEmpty().lines()) {
                val p = line.split('|')
                if (p.size < 4 || p[0].isBlank() || out.any { it.id == p[0] }) continue
                val sort = p[3].takeIf { x -> SORTS.any { it.first == x } } ?: SORT_MANUAL
                val ids = p.getOrNull(4).orEmpty().split(',').filter { it.isNotBlank() }.distinct().toMutableList()
                // 1.5.2: built-in folders can be renamed too (Tom); blank means the default name.
                val name = if (p[0] in BUILT_IN) p[1].ifBlank { builtInName(p[0]) } else p[1].ifBlank { "Folder" }
                out += LookFolder(p[0], name, p[2] != "0", sort, ids, p.getOrNull(5)?.takeIf { it.isNotBlank() && p[0] !in BUILT_IN })
            }
            for (b in BUILT_IN) if (out.none { it.id == b }) out += LookFolder(b, builtInName(b))
            for (f in out) {
                val par = f.parent ?: continue
                if (out.none { it.id == par } || par in BUILT_IN) f.parent = null
            }
            // Break loops: walk up from each folder; meeting itself again cuts its link.
            for (f in out) {
                val seen = HashSet<String>()
                var cur: LookFolder? = f
                while (cur?.parent != null) {
                    if (!seen.add(cur.id)) { f.parent = null; break }
                    cur = out.firstOrNull { it.id == cur!!.parent }
                }
            }
            if (out.none { it.visible && it.parent == null }) out.first { it.parent == null }.visible = true
            return out
        }

        fun serializeLastUsed(m: Map<String, Long>): String = m.entries.joinToString(",") { "${it.key}=${it.value}" }
        fun parseLastUsed(s: String?): MutableMap<String, Long> {
            val out = HashMap<String, Long>()
            for (kv in s.orEmpty().split(',')) {
                val i = kv.lastIndexOf('=')
                if (i > 0) kv.substring(i + 1).toLongOrNull()?.let { out[kv.substring(0, i)] = it }
            }
            return out
        }
    }
}

// ---------- folder operations on the library ----------

fun LookLibrary.folderById(id: String?): LookFolder? = folders.firstOrNull { it.id == id }
/** Top-level folders shown as tabs (subfolders live inside their parent). */
fun LookLibrary.visibleFolders(): List<LookFolder> = folders.filter { it.visible && it.parent == null }

// ---------- subfolders (1.2.1) ----------

/** Folders directly inside [parentId] (null = top level), in order. */
fun LookLibrary.children(parentId: String?): List<LookFolder> = folders.filter { it.parent == parentId }

/** Every folder below [f], depth-first in order. */
fun LookLibrary.descendants(f: LookFolder): List<LookFolder> = children(f.id).flatMap { listOf(it) + descendants(it) }

/** [f] and the folders above it, outermost first. */
fun LookLibrary.ancestry(f: LookFolder): List<LookFolder> {
    val out = ArrayList<LookFolder>()
    var cur: LookFolder? = f
    while (cur != null && out.size < 64) { out.add(0, cur); cur = folderById(cur.parent) }
    return out
}

fun LookLibrary.depth(f: LookFolder): Int = ancestry(f).size - 1
fun LookLibrary.topOf(f: LookFolder): LookFolder = ancestry(f).first()
/** "Film pack 2 › Slide". */
fun LookLibrary.path(f: LookFolder): String = ancestry(f).joinToString(" › ") { it.name }

/** Every folder as (folder, depth), depth-first: the order of a tree view. */
fun LookLibrary.tree(): List<Pair<LookFolder, Int>> {
    val out = ArrayList<Pair<LookFolder, Int>>()
    fun walk(parent: String?, d: Int) { for (f in children(parent)) { out += f to d; walk(f.id, d + 1) } }
    walk(null, 0)
    return out
}

/** Shown in the tray: visible itself and every folder above it visible. */
fun LookLibrary.shown(f: LookFolder): Boolean = ancestry(f).all { it.visible }

/** [f]'s own looks (in its sort order), then each subfolder's, without repeats. */
fun LookLibrary.subtreeLooks(f: LookFolder): List<LookEntry> {
    val seen = HashSet<String>()
    return (listOf(f) + descendants(f)).flatMap { folderLooks(it) }.filter { seen.add(it.id) }
}

/** Same as [subtreeLooks], with the folder each look comes from. */
fun LookLibrary.subtreeLooksWithOwner(f: LookFolder, onlyShown: Boolean = false): List<Pair<LookEntry, LookFolder>> {
    val seen = HashSet<String>()
    return (listOf(f) + descendants(f).filter { !onlyShown || shown(it) }).flatMap { o -> folderLooks(o).map { it to o } }.filter { seen.add(it.first.id) }
}

/** Whether [f] may go inside [parentId] (null = top level): built-ins stay at the top, never inside itself or its own subfolders. */
fun LookLibrary.canNest(f: LookFolder, parentId: String?): Boolean {
    if (parentId == null) return true
    if (f.builtIn) return false
    val p = folderById(parentId) ?: return false
    if (p.builtIn || p.id == f.id) return false
    return descendants(f).none { it.id == p.id }
}

/**
 * Puts folder [id] inside [parentId] (null = top level), before sibling [beforeId] or, when that is null, last among its
 * new siblings. Its subfolders come with it. Returns false when the move isn't allowed or changes nothing.
 */
fun LookLibrary.moveFolderTo(id: String, parentId: String?, beforeId: String? = null): Boolean {
    val f = folderById(id) ?: return false
    if (!canNest(f, parentId)) return false
    if (beforeId == id) return false
    val before = beforeId?.let { folderById(it) }?.takeIf { it.parent == parentId }
    val oldIndex = folders.indexOf(f); val oldParent = f.parent
    folders.remove(f)
    f.parent = parentId
    val at = if (before != null) folders.indexOf(before) else {
        // After the last sibling (and whatever it holds), else right after the parent, else at the end.
        val sibs = folders.filter { it.parent == parentId }
        val anchor = sibs.lastOrNull()?.let { s -> (listOf(s) + descendants(s)).maxOf { folders.indexOf(it) } }
            ?: parentId?.let { folders.indexOf(folderById(it)) }
        if (anchor == null) folders.size else anchor + 1
    }
    folders.add(at, f)
    if (oldParent == parentId && folders.indexOf(f) == oldIndex) return false
    if (folders.none { it.visible && it.parent == null }) f.visible = true
    return true
}

/** Members of [f] in their manual order (before any sort). */
fun LookLibrary.manualIds(f: LookFolder): List<String> {
    val members: List<String> = when (f.id) {
        LookFolder.QUICK -> return slots.filter { byId(it) != null }
        LookFolder.MINE -> looks.map { it.id }
        LookFolder.FILM -> listOf(LookLibrary.PHONE_ENTRY.id) + LookLibrary.FILM_LOOKS.map { it.id }
        else -> return f.lookIds.filter { byId(it) != null }.distinct()
    }
    val set = members.toSet()
    val ordered = f.lookIds.filter { it in set }.distinct()
    return ordered + members.filter { it !in ordered }
}

/** Members of [f] as entries, in the folder's sort order. */
fun LookLibrary.folderLooks(f: LookFolder): List<LookEntry> = sortLooks(manualIds(f).mapNotNull { byId(it) }, f.sort)

/** [entries] in [sort] order (Manual keeps them as given). Used by folders and by the All view's own sort (1.2.2). */
fun LookLibrary.sortLooks(entries: List<LookEntry>, sort: String): List<LookEntry> = when (sort) {
    LookFolder.SORT_NAME -> entries.sortedBy { it.name.lowercase() }
    LookFolder.SORT_STOCK -> entries.sortedWith(compareBy({ baseById(it.recipe.base).name.lowercase() }, { it.name.lowercase() }))
    LookFolder.SORT_RECENT -> entries.withIndex()
        .sortedWith(compareBy({ -(lastUsed[it.value.id] ?: 0L) }, { it.index })).map { it.value }
    else -> entries
}

/**
 * What "Not in a folder" shows: a saved look (not a film stock) that is neither a quick look nor in any of your folders
 * or subfolders. All mine doesn't count, it holds everything. (1.2.2; 1.2.3: Quick and film stocks count as filed.)
 */
fun LookLibrary.unfiled(id: String): Boolean =
    looks.any { it.id == id } && slotOf(id) < 0 && folders.none { !it.builtIn && id in it.lookIds }

fun LookLibrary.inFolder(f: LookFolder, id: String) = id in manualIds(f)

fun LookLibrary.addFolder(name: String, parentId: String? = null): LookFolder {
    var n = folders.size + 1
    while (folders.any { it.id == "f$n" }) n++
    val f = LookFolder("f$n", name.trim().ifBlank { "Folder" })
    folders += f
    val p = parentId?.let { folderById(it) }
    if (p != null && !p.builtIn) moveFolderTo(f.id, p.id)
    return f
}

fun LookLibrary.renameFolder(id: String, name: String) {
    val f = folderById(id) ?: return
    if (name.isNotBlank()) f.name = name.trim()
}

/** Deletes a custom folder (the looks stay). Its subfolders move up into its place. Built-ins can't be deleted. */
fun LookLibrary.deleteFolder(id: String): Boolean {
    val f = folderById(id) ?: return false
    if (f.builtIn) return false
    for (c in children(f.id)) c.parent = f.parent
    folders.remove(f)
    if (folders.none { it.visible && it.parent == null }) folders.first { it.parent == null }.visible = true
    return true
}

/** The folder and every folder under it. */
fun LookLibrary.folderTree(id: String): List<LookFolder> {
    val out = mutableListOf<LookFolder>()
    fun walk(fid: String) { folderById(fid)?.let { out += it; children(fid).forEach { c -> walk(c.id) } } }
    walk(id); return out
}

/**
 * 1.4.5: what deleting a folder takes with it (Tom: deleting a folder should delete its subfolders and contents):
 * [first] the folders (it and all below), [second] the looks inside them that go too, [third] looks that stay because
 * they are also filed elsewhere (another folder of yours, or Quick). Built-in film stocks never go.
 */
fun LookLibrary.folderDeletePlan(id: String): Triple<List<LookFolder>, List<String>, List<String>> {
    val tree = folderTree(id)
    if (tree.isEmpty() || tree.first().builtIn) return Triple(emptyList(), emptyList(), emptyList())
    val treeIds = tree.map { it.id }.toSet()
    val inside = tree.flatMap { it.lookIds }.distinct().filter { lid -> looks.any { it.id == lid && !it.builtIn } }
    val elsewhere = inside.filter { lid -> slotOf(lid) >= 0 || folders.any { f -> !f.builtIn && f.id !in treeIds && lid in f.lookIds } }
    return Triple(tree, inside - elsewhere.toSet(), elsewhere)
}

/** The confirmation for [deleteFolderTree]: what goes and what stays. */
fun LookLibrary.folderDeleteMessage(id: String): String {
    val (tree, gone, stay) = folderDeletePlan(id)
    val name = tree.firstOrNull()?.name ?: ""
    val subs = tree.size - 1
    val parts = mutableListOf<String>()
    if (subs > 0) parts += if (subs == 1) "1 subfolder" else "$subs subfolders"
    if (gone.isNotEmpty()) parts += if (gone.size == 1) "1 look" else "${gone.size} looks"
    var m = if (parts.isEmpty()) "Delete the folder “$name”? It's empty." else "Delete “$name” with ${parts.joinToString(" and ")}?"
    if (stay.isNotEmpty()) m += " " + (if (stay.size == 1) "1 look is" else "${stay.size} looks are") + " also in other folders or Quick and stay there."
    if (gone.isNotEmpty()) m += " Deleted looks can't be brought back."
    return m
}

/** Deletes a folder with its subfolders and the looks that are only in them ([folderDeletePlan]). */
fun LookLibrary.deleteFolderTree(id: String): Boolean {
    val (tree, gone, _) = folderDeletePlan(id)
    if (tree.isEmpty()) return false
    if (gone.isNotEmpty()) deleteLooks(gone)
    for (f in tree.reversed()) folders.remove(f)
    if (folders.none { it.visible && it.parent == null }) folders.first { it.parent == null }.visible = true
    return true
}

/** Shows or hides a folder (a hidden folder hides its subfolders too). Hiding the last visible top-level one is refused. */
fun LookLibrary.setFolderVisible(id: String, visible: Boolean): Boolean {
    val f = folderById(id) ?: return false
    if (!visible && f.visible && f.parent == null && folders.count { it.visible && it.parent == null } <= 1) return false
    f.visible = visible
    return true
}

/** Moves a folder earlier (−1) or later (+1) among its siblings. */
fun LookLibrary.moveFolder(id: String, delta: Int) {
    val f = folderById(id) ?: return
    val sibs = children(f.parent)
    val i = sibs.indexOf(f)
    val j = (i + delta).coerceIn(0, sibs.lastIndex)
    if (j == i) return
    if (delta < 0) moveFolderTo(f.id, f.parent, sibs[j].id)
    else moveFolderTo(f.id, f.parent, sibs.getOrNull(j + 1)?.id)
}

fun LookLibrary.setSort(id: String, sort: String) {
    if (LookFolder.SORTS.none { it.first == sort }) return
    val f = folderById(id) ?: return
    f.sort = sort
}

/** Adds look [lookId] to [folderId]: custom folders append; Quick pins; All mine / Film stocks already hold theirs. */
fun LookLibrary.addToFolder(folderId: String, lookId: String) {
    val f = folderById(folderId) ?: return
    if (byId(lookId) == null) return
    when (f.id) {
        LookFolder.QUICK -> pin(lookId)
        LookFolder.MINE, LookFolder.FILM -> {}
        else -> if (lookId !in f.lookIds) f.lookIds += lookId
    }
}

/** Removes a look from a folder. All mine / Film stocks can't lose looks this way (returns false). */
fun LookLibrary.removeFromFolder(folderId: String, lookId: String): Boolean {
    val f = folderById(folderId) ?: return false
    return when (f.id) {
        LookFolder.QUICK -> { unpin(lookId); true }
        LookFolder.MINE, LookFolder.FILM -> false
        else -> f.lookIds.remove(lookId)
    }
}

/** Moves a look earlier (−1) or later (+1) in a folder's manual order. */
fun LookLibrary.moveInFolder(folderId: String, lookId: String, delta: Int) {
    val f = folderById(folderId) ?: return
    if (f.id == LookFolder.QUICK) { move(lookId, delta); return }
    val ids = manualIds(f).toMutableList()
    val i = ids.indexOf(lookId)
    if (i < 0) return
    val j = (i + delta).coerceIn(0, ids.lastIndex)
    if (j == i) return
    ids.removeAt(i); ids.add(j, lookId)
    f.lookIds.clear(); f.lookIds += ids
}

/** Puts [ids] in a new folder named [name] (inside [parentId] if given) and returns it. */
fun LookLibrary.addFolderWith(name: String, ids: List<String>, parentId: String? = null): LookFolder =
    addFolder(name, parentId).also { f -> ids.forEach { addToFolder(f.id, it) } }

/**
 * Files imported looks: a new folder [name] (inside [parentId] if given) holding them; looks under a section heading of the
 * file go into a subfolder named after it, in the order the sections appear. [sections] is parallel to [ids].
 */
fun LookLibrary.addImportFolder(name: String, ids: List<String>, sections: List<String?>, parentId: String? = null): LookFolder {
    val top = addFolder(name, parentId)
    val subs = LinkedHashMap<String, LookFolder>()
    ids.forEachIndexed { i, id ->
        val sec = sections.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() }
        val target = if (sec == null) top else subs.getOrPut(sec.lowercase()) { addFolder(sec, top.id) }
        addToFolder(target.id, id)
    }
    return top
}

/** What a drop of looks onto a folder did. */
enum class DropResult { ADDED, MOVED, NOTHING, REFUSED }

/**
 * Looks dragged from folder [fromId] (null = from All) dropped on folder [toId]. Between your own folders they move;
 * otherwise they are added (Quick pins them, the source keeps them). All mine and Film stocks refuse (they fill themselves).
 */
fun LookLibrary.dropLooks(ids: List<String>, fromId: String?, toId: String): DropResult {
    val to = folderById(toId) ?: return DropResult.REFUSED
    if (to.id == LookFolder.MINE || to.id == LookFolder.FILM) return DropResult.REFUSED
    if (fromId == toId) return DropResult.NOTHING
    val from = folderById(fromId)
    val n = addToFolder(ids, toId)
    if (from != null && !from.builtIn && !to.builtIn) {
        val r = removeFromFolder(ids.filter { inFolder(to, it) }, from.id)
        return if (r > 0 || n > 0) DropResult.MOVED else DropResult.NOTHING
    }
    return if (n > 0) DropResult.ADDED else DropResult.NOTHING
}

/**
 * Looks dragged onto look [targetId] of folder [ownerId]: reordered there when they come from that folder,
 * else dropped into it first ([dropLooks]) and then put next to the target. Switches the folder to Manual order.
 */
fun LookLibrary.dropOnLook(ids: List<String>, fromId: String?, ownerId: String, targetId: String): Boolean {
    val owner = folderById(ownerId) ?: return false
    var changed = false
    if (fromId != ownerId && (owner.id == LookFolder.QUICK || !owner.builtIn)) changed = dropLooks(ids, fromId, ownerId) != DropResult.NOTHING
    val moving = ids.filter { inFolder(owner, it) }
    if (moving.isEmpty()) return changed
    if (owner.sort != LookFolder.SORT_MANUAL) { owner.sort = LookFolder.SORT_MANUAL; changed = true }
    return reorderInFolder(owner.id, moving, targetId) || changed
}

/** Whether "Remove from this folder" makes sense: not for All mine / Film stocks. */
fun LookLibrary.removeFromFolderAllowed(f: LookFolder) = f.id != LookFolder.MINE && f.id != LookFolder.FILM

// ---------- several looks at once (0.9.3 multi-select, drag and drop) ----------

/** Adds [ids] to [folderId]; looks already there (or unknown) are skipped. Returns how many were newly added. */
fun LookLibrary.addToFolder(ids: List<String>, folderId: String): Int {
    val f = folderById(folderId) ?: return 0
    var n = 0
    for (id in ids.distinct()) {
        if (byId(id) == null) continue
        val was = inFolder(f, id)
        addToFolder(folderId, id)
        if (!was && inFolder(f, id)) n++
    }
    return n
}

/** Removes [ids] from [folderId] (not All mine / Film stocks). Returns how many were actually in it. */
fun LookLibrary.removeFromFolder(ids: List<String>, folderId: String): Int {
    val f = folderById(folderId) ?: return 0
    if (!removeFromFolderAllowed(f)) return 0
    var n = 0
    for (id in ids.distinct()) {
        if (!inFolder(f, id)) continue
        removeFromFolder(folderId, id); n++
    }
    return n
}

/** Deletes saved looks everywhere (library, quick looks, every folder). Film looks are skipped. Returns how many were deleted. */
fun LookLibrary.deleteLooks(ids: List<String>): Int {
    val gone = ids.distinct().filter { id -> looks.any { it.id == id } }
    val wasActive = activeId in gone
    gone.forEach { remove(it) }
    if (wasActive) activate(null)
    return gone.size
}

/**
 * Moves [ids] next to [targetId] in the manual order of [folderId]: dragging down puts them after the target,
 * dragging up before it. Returns false when nothing changed.
 */
fun LookLibrary.reorderInFolder(folderId: String, ids: List<String>, targetId: String): Boolean {
    val f = folderById(folderId) ?: return false
    val orig = manualIds(f)
    val ti = orig.indexOf(targetId)
    if (ti < 0) return false
    val moved = orig.filter { it in ids && it != targetId }
    if (moved.isEmpty()) return false
    val down = orig.indexOf(moved.first()) < ti
    val rest = orig.filter { it !in moved }
    val out = rest.toMutableList().apply { addAll(rest.indexOf(targetId) + if (down) 1 else 0, moved) }
    if (out == orig) return false
    if (f.id == LookFolder.QUICK) { slots.clear(); slots += out } else { f.lookIds.clear(); f.lookIds += out }
    return true
}

/** One `sfl1:` code per line for the saved looks in [ids] (film looks have no code). */
fun LookLibrary.shareCodes(ids: List<String>): String =
    ids.distinct().mapNotNull { id -> looks.firstOrNull { it.id == id } }.joinToString("\n") { Recipe.shareCode(it.name, it.recipe) }

/** Looks per page of the d-pad tray, always inside the allowed ranges. */
object LooksDensity {
    val GRID_ROWS = 1..3
    val GRID_COLS = 3..6
    val LIST_ROWS = 3..8
    const val DEF_GRID_ROWS = 2
    const val DEF_GRID_COLS = 4
    const val DEF_LIST_ROWS = 4
    fun gridRows(v: Int) = v.coerceIn(GRID_ROWS)
    fun gridCols(v: Int) = v.coerceIn(GRID_COLS)
    fun listRows(v: Int) = v.coerceIn(LIST_ROWS)
}

/**
 * A folder name from an imported file's name (1.2.1): "Safelight-film-pack-2.txt" → "Film pack 2". Drops the extension and a leading
 * "Safelight"/"Spektra Cam", turns - and _ into spaces, capitalises the first letter. Null or nothing left → "Imported".
 */
fun importFolderName(fileName: String?): String {
    var n = fileName?.substringAfterLast('/')?.substringBeforeLast('.') ?: return "Imported"
    n = n.replace(Regex("[-_]+"), " ").replace(Regex("\\s+"), " ").trim()
    n = n.replace(Regex("^(safelight|spektra ?cam)\\b\\s*", RegexOption.IGNORE_CASE), "").trim()
    return if (n.isEmpty()) "Imported" else n.replaceFirstChar { it.uppercase() }
}
