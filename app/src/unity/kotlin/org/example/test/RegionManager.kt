package org.example.test

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URL
import java.util.zip.ZipInputStream

data class Region(val name: String, val lat: Double, val lon: Double)

/**
 * Installs region packs (.zip) into <externalFilesDir>/map/, which is exactly Unity's Application.persistentDataPath + "/map".
 * Pack layout: region.json {"name","lat","lon"}, terrain/14/{x}/{y}.png, buildings/14/{x}/{y}.geojson
 * Works from a URL (user downloads) or a local file (SAF import), so no backend is needed to test.
 */
class RegionManager(private val ctx: Context) {
    private val root get() = File(ctx.getExternalFilesDir(null), "map").also { it.mkdirs() }
    private val regionsDir get() = File(root, "regions").also { it.mkdirs() }

    fun installed(): List<Region> = regionsDir.listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull {
        runCatching { JSONObject(it.readText()).let { j -> Region(j.getString("name"), j.getDouble("lat"), j.getDouble("lon")) } }.getOrNull()
    }.sortedBy { it.name }

    fun delete(r: Region) { File(regionsDir, safe(r.name) + ".json").delete() }   // tiles are shared; add per-region pruning later

    suspend fun download(url: String, onBytes: (Long) -> Unit = {}) = install({ URL(url).openStream() }, onBytes)

    suspend fun install(open: () -> InputStream, onBytes: (Long) -> Unit = {}): Result<Region> = withContext(Dispatchers.IO) {
        runCatching {
            var region: Region? = null; var total = 0L
            ZipInputStream(open().buffered()).use { zin ->
                generateSequence { zin.nextEntry }.forEach { e ->
                    if (e.isDirectory) return@forEach
                    if (e.name == "region.json") {
                        val j = JSONObject(zin.readBytes().decodeToString())
                        region = Region(j.getString("name"), j.getDouble("lat"), j.getDouble("lon")); return@forEach
                    }
                    val out = File(root, e.name)
                    require(out.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "bad zip entry" }   // zip-slip guard
                    out.parentFile?.mkdirs()
                    out.outputStream().use { o -> zin.copyTo(o) }
                    total += e.compressedSize.coerceAtLeast(0); onBytes(total)
                }
            }
            val r = requireNotNull(region) { "region.json missing in pack" }
            File(regionsDir, safe(r.name) + ".json").writeText(JSONObject().put("name", r.name).put("lat", r.lat).put("lon", r.lon).toString())
            r
        }
    }
    private fun safe(n: String) = n.replace(Regex("[^A-Za-z0-9_-]"), "_")
}
