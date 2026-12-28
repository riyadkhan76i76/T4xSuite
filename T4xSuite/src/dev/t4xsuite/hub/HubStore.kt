package dev.t4xsuite.hub

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import com.google.gson.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections

/** Worker-thread storage only. Constructing/loading this class never starts a tool or a network request. */
class HubStore(context: Context) {
    private val app = context.applicationContext
    private val directory get() = File(app.filesDir, "t4x_hub")
    private val modulesDirectory get() = File(directory, "modules")
    private val cacheFile get() = File(directory, "store_cache.json")
    private val installOrderFile get() = File(directory, "install_order.json")
    @Volatile var lastLoadWarnings: List<String> = emptyList()
        private set

    fun loadModules(): List<HubModule> = synchronized(lock) {
        prepareDirectories()
        val bundled = LinkedHashMap<String, HubModule>()
        val installed = ArrayList<HubModule>()
        val warnings = ArrayList<String>()
        for (section in listOf("tools", "payloads", "wiki")) {
            val expected = when (section) { "tools" -> HubSection.TOOLS; "payloads" -> HubSection.PAYLOADS; else -> HubSection.WIKI }
            for (name in app.assets.list("hub/$section").orEmpty().filter { it.endsWith(".t4x") }.sorted()) {
                try {
                    val module = app.assets.open("hub/$section/$name").use { HubEngine.parseModule(readModule(it), true) }
                    require(module.section == expected && name == "${module.id}.t4x") { "Asset identity mismatch" }
                    val old = bundled[module.id]
                    require(old == null) { "Duplicate built-in identity" }
                    bundled[module.id] = module
                } catch (_: Exception) { warnings += "Skipped invalid built-in module: $name" }
            }
        }
        for (file in modulesDirectory.listFiles().orEmpty().filter { it.name.endsWith(".t4x") }.sortedBy { it.name }) {
            try {
                require(file.isFile && file.canonicalFile == File(modulesDirectory.canonicalFile, file.name)) { "Unsafe module file" }
                require(file.length() <= HubLimits.MAX_MODULE_BYTES)
                val module = file.inputStream().use { HubEngine.parseModule(readModule(it), false) }
                require(file.name == "${module.id}.t4x") { "Module filename/id mismatch" }
                val old = bundled[module.id]
                require(old == null || module.section == old.section) { "Module section cannot change" }
                installed += module
            } catch (_: Exception) { warnings += "Skipped invalid installed module: ${file.name}" }
        }
        val orders = try { loadInstallOrder() } catch (_: Exception) {
            warnings += "Invalid module install order; using stable legacy order"
            emptyMap()
        }
        lastLoadWarnings = Collections.unmodifiableList(warnings)
        HubEngine.mergeModules(bundled.values.toList(), installed, orders)
    }

    fun importModule(rawJson: String): HubModule = synchronized(lock) {
        val module = HubEngine.parseModule(rawJson, false)
        prepareDirectories()
        val modules = loadModules()
        val current = modules.firstOrNull { it.id == module.id }
        require(current == null || current.section == module.section) { "Module section cannot change" }
        require(current == null || HubEngine.compareVersions(module.version, current.version) > 0) { "Import requires a newer module version" }
        val orders = HubEngine.recordModuleInstall(loadInstallOrder(), modules.filter { !it.builtIn }.map { it.id }.toSet(), module.id)
        // Persist the order first: a successful module rename always has its original order on disk.
        // A failed rename leaves only a reservation, pruned on the next import if the ID is absent.
        atomicWrite(installOrderFile, HubEngine.serializeModuleInstallOrder(orders).toByteArray(Charsets.UTF_8))
        atomicWrite(File(modulesDirectory, "${module.id}.t4x"), rawJson.toByteArray(Charsets.UTF_8))
        module
    }

    /** Takes ownership of the input, including closing it on rejection. */
    fun importModule(input: InputStream): HubModule = input.use { importModule(readModule(it)) }

    /** Removes only a canonical app-private import; built-in assets remain packaged and immutable. */
    fun removeModule(id: String): Boolean = synchronized(lock) {
        require(HubLimits.ID_PATTERN.matches(id)) { "Invalid module id" }
        prepareDirectories()
        val target = File(modulesDirectory, "$id.t4x")
        require(target.canonicalFile == File(modulesDirectory.canonicalFile, target.name)) { "Unsafe module file" }
        !target.exists() || target.isFile && target.delete()
    }

    fun loadStoreCache(baseUrl: String = HubLimits.DEFAULT_STORE_URL): StoreCache? = synchronized(lock) {
        prepareDirectories()
        if (!cacheFile.isFile) return@synchronized null
        try {
            require(cacheFile.canonicalFile == File(directory.canonicalFile, cacheFile.name))
            val raw = cacheFile.inputStream().use { HubEngine.decodeUtf8(HubEngine.readBytes(it, HubLimits.MAX_INDEX_BYTES * 2 + 4096)) }
            val root = HubEngine.parseJson(raw, HubLimits.MAX_INDEX_BYTES * 2 + 4096).asJsonObject
            require(root.keySet() == setOf("base_url", "etag", "index"))
            require(root.get("base_url").asString == baseUrl.trimEnd('/'))
            val tag = root.get("etag").let { if (it.isJsonNull) null else {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                it.asString.also { value -> require(value.length <= 1024 && value.none { c -> c < ' ' || c == '\u007f' }) }
            } }
            val json = root.get("index").toString()
            StoreCache(tag, json, HubEngine.parseStoreIndex(json))
        } catch (_: Exception) { null }
    }

    /** A failed check leaves the last good catalog on disk for offline badges. Caller handles the error. */
    fun refreshStoreIndex(baseUrl: String = HubLimits.DEFAULT_STORE_URL): StoreCache = synchronized(lock) {
        val cached = loadStoreCache(baseUrl)
        val response = HubEngine.fetchStoreIndex(baseUrl, cached?.etag)
        val json = if (response.notModified) (cached ?: throw StoreCatalogFormatException("HTTP 304 without cached catalog")).indexJson
            else requireNotNull(response.indexJson)
        val result = StoreCache(response.etag, json, HubEngine.parseStoreIndex(json))
        val envelope = JsonObject().apply {
            addProperty("base_url", baseUrl.trimEnd('/')); addProperty("etag", result.etag)
            add("index", HubEngine.parseJson(json, HubLimits.MAX_INDEX_BYTES))
        }
        atomicWrite(cacheFile, envelope.toString().toByteArray(Charsets.UTF_8))
        result
    }

    private fun loadInstallOrder(): Map<String, Long> {
        require(installOrderFile.canonicalFile == File(directory.canonicalFile, installOrderFile.name)) { "Unsafe install order file" }
        if (!installOrderFile.exists()) return emptyMap()
        require(installOrderFile.isFile) { "Invalid install order file" }
        return installOrderFile.inputStream().use {
            HubEngine.parseModuleInstallOrder(HubEngine.decodeUtf8(HubEngine.readBytes(it, HubLimits.MAX_INSTALL_ORDER_BYTES)))
        }
    }

    private fun prepareDirectories() {
        require(directory.isDirectory || directory.mkdirs()) { "Cannot create Hub storage" }
        require(directory.canonicalFile == File(app.filesDir.canonicalFile, "t4x_hub")) { "Unsafe Hub directory" }
        require(modulesDirectory.isDirectory || modulesDirectory.mkdirs()) { "Cannot create module storage" }
        require(modulesDirectory.canonicalFile == File(directory.canonicalFile, "modules")) { "Unsafe module directory" }
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        require(target.canonicalFile == File(requireNotNull(target.parentFile).canonicalFile, target.name)) { "Unsafe storage target" }
        val temporary = File.createTempFile(".hub-", ".pending", target.parentFile)
        try {
            FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { temporary.delete() }
    }

    private fun readModule(input: InputStream): String = HubEngine.decodeUtf8(HubEngine.readBytes(input, HubLimits.MAX_MODULE_BYTES))
    companion object { private val lock = Any() }
}

/** No WebView/SVG document loading. Render the validated basic geometry directly on a tiny native bitmap. */
fun renderModuleIcon(context: Context, module: HubModule, sizePx: Int): Drawable {
    val size = sizePx.coerceIn(1, 128)
    if (module.iconSvg != null) try {
        val svg = HubEngine.parseSvgIcon(module.iconSvg)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(size / svg.viewBox[2], size / svg.viewBox[3])
        canvas.translate(-svg.viewBox[0], -svg.viewBox[1])
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD6B56D.toInt() }
        for (shape in svg.shapes) {
            val attrs = svg.attributes + shape.attributes
            val path = when (shape.kind) {
                "path" -> basicPath(requireNotNull(attrs["d"]))
                "circle" -> Path().apply { addCircle(attrs.number("cx"), attrs.number("cy"), attrs.number("r"), Path.Direction.CW) }
                else -> Path().apply {
                    val x = attrs.number("x"); val y = attrs.number("y")
                    addRoundRect(RectF(x, y, x + attrs.number("width"), y + attrs.number("height")),
                        attrs.number("rx", attrs.number("ry")), attrs.number("ry", attrs.number("rx")), Path.Direction.CW)
                }
            }
            path.fillType = if (attrs["fill-rule"] == "evenodd") Path.FillType.EVEN_ODD else Path.FillType.WINDING
            if (attrs["fill"] != "none") { paint.style = Paint.Style.FILL; canvas.drawPath(path, paint) }
            if (attrs["stroke"] != null && attrs["stroke"] != "none") {
                paint.style = Paint.Style.STROKE; paint.strokeWidth = attrs.number("stroke-width", 1f)
                paint.strokeCap = when (attrs["stroke-linecap"]) { "round" -> Paint.Cap.ROUND; "square" -> Paint.Cap.SQUARE; else -> Paint.Cap.BUTT }
                paint.strokeJoin = when (attrs["stroke-linejoin"]) { "round" -> Paint.Join.ROUND; "bevel" -> Paint.Join.BEVEL; else -> Paint.Join.MITER }
                canvas.drawPath(path, paint)
            }
        }
        return BitmapDrawable(context.resources, bitmap)
    } catch (_: Exception) { /* Try the optional raster icon, then the bundled fallback. */ }
    if (module.iconBase64 != null) try {
        val bytes = HubEngine.decodeIconBase64(module.iconBase64)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..16384 && bounds.outHeight in 1..16384 &&
            bounds.outWidth.toLong() * bounds.outHeight <= 64L * 1024 * 1024 && bounds.outWidth == bounds.outHeight)
        var sample = 1
        while ((bounds.outWidth + sample - 1) / sample > size || (bounds.outHeight + sample - 1) / sample > size) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        require(decoded.width <= 128 && decoded.height <= 128)
        val bitmap = if (decoded.config == Bitmap.Config.ARGB_8888) decoded else {
            requireNotNull(decoded.copy(Bitmap.Config.ARGB_8888, false)).also { decoded.recycle() }
        }
        return BitmapDrawable(context.resources, bitmap)
    } catch (_: Exception) { /* Invalid or oversized images use the local vector. */ }
    val id = context.resources.getIdentifier("ic_liquid_hub", "drawable", context.packageName)
    return requireNotNull(context.getDrawable(id)).mutate().apply { setTint(0xFFD6B56D.toInt()) }
}

private fun Map<String, String>.number(key: String, fallback: Float = 0f): Float = get(key)?.toFloat() ?: fallback

/** Android's framework PathParser is not public SDK API; this explicit subset avoids hidden APIs/dependencies. */
private fun basicPath(data: String): Path {
    val path = Path(); var x = 0f; var y = 0f; var sx = 0f; var sy = 0f
    for (command in HubEngine.parseSvgPath(data)) {
        val n = command.values; val relative = command.verb.isLowerCase()
        fun px(i: Int) = n[i] + if (relative) x else 0f
        fun py(i: Int) = n[i] + if (relative) y else 0f
        when (command.verb.uppercaseChar()) {
            'M' -> { val nx = px(0); val ny = py(1); path.moveTo(nx, ny); x = nx; y = ny; sx = x; sy = y }
            'L' -> { val nx = px(0); val ny = py(1); path.lineTo(nx, ny); x = nx; y = ny }
            'H' -> { x = px(0); path.lineTo(x, y) }
            'V' -> { y = py(0); path.lineTo(x, y) }
            'C' -> { val nx = px(4); val ny = py(5); path.cubicTo(px(0), py(1), px(2), py(3), nx, ny); x = nx; y = ny }
            'Q' -> { val nx = px(2); val ny = py(3); path.quadTo(px(0), py(1), nx, ny); x = nx; y = ny }
            'Z' -> { path.close(); x = sx; y = sy }
        }
    }
    return path
}
