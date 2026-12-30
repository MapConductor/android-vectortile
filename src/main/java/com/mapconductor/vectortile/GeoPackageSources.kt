package com.mapconductor.vectortile

import com.mapconductor.geopackage.GeoPackage
import com.mapconductor.geopackage.GeoPackageFeatureTable
import com.mapconductor.geopackage.GeoPackageVectorTiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * The GeoPackages a style reads features from, and the style rewritten to
 * name their tiles.
 *
 * A source names a GeoPackage the way a PMTiles archive is named:
 *
 * ```json
 * "sources": { "gpkg": { "type": "vector", "url": "geopackage://https://example.com/data.gpkg" } }
 * ```
 *
 * and every feature table is a source layer, named after the table. Nothing
 * reads that scheme -- neither the renderer here nor a map that draws a style
 * itself -- so each such source becomes a tile template this class answers
 * by cutting the tables into MVT as tiles are asked for
 * ([GeoPackageVectorTiles]): [INTERNAL_SCHEME] for the renderer ([rewrite]),
 * the local tile server for a map ([rewriteServedBy]). Only the tables the
 * style's layers draw are read. The source's zoom range and bounds are filled
 * in from the tables unless the style sets them.
 *
 * A template is named after the file, the tables drawn and the file's change
 * counter, so a tile kept from before is never served for a file that has
 * since been written.
 *
 * js-vectortile's `serveGeoPackages` is the same on the web.
 */
internal class GeoPackageSources(
    private val headers: Map<String, String>,
) : Closeable {
    /** What a template's token stands for. */
    private class Served(
        val location: String,
        val tables: List<String>,
    ) {
        @Volatile
        var tiles: GeoPackageVectorTiles? = null
    }

    private val served = ConcurrentHashMap<String, Served>()
    private val opened = ConcurrentHashMap<String, GeoPackage>()
    private val reports = java.util.Collections.synchronizedList(ArrayList<String>())

    /**
     * [styleJson] with its GeoPackage sources read by [tile]. Opens files not
     * yet open, which reads them: call it off the main thread. The style
     * comes back unchanged when it names no GeoPackage.
     *
     * @throws IOException when a GeoPackage cannot be opened
     */
    fun rewrite(styleJson: String): String = rewrite(styleJson) { token -> "$INTERNAL_SCHEME$token/{z}/{x}/{y}" }

    /**
     * [styleJson] with its GeoPackage sources served under [filesUrl], for a
     * map that draws the style itself; [servedFile] answers the requests.
     */
    fun rewriteServedBy(
        styleJson: String,
        filesUrl: String,
    ): String = rewrite(styleJson) { token -> "$filesUrl/$SERVED_DIR/$token/{z}/{x}/{y}.mvt" }

    /**
     * [styleJson] with each GeoPackage source's zoom range, bounds and the
     * file's change counter written in, and the `geopackage://` URL left as it
     * is: what an offline package keeps, so the style is rewritten later
     * without opening the file -- which, for a remote file on a device with no
     * network, is the difference between a map and an error.
     */
    fun annotate(styleJson: String): String = rewrite(styleJson, template = null)

    /** What a style drew that cannot be shown, since last asked. */
    fun takeReports(): List<String> =
        synchronized(reports) {
            val out = reports.toList()
            reports.clear()
            out
        }

    private fun rewrite(
        styleJson: String,
        template: ((token: String) -> String)?,
    ): String {
        if (!mayName(styleJson)) return styleJson
        val style = JSONObject(styleJson)
        val sources = style.optJSONObject("sources") ?: return styleJson
        val layers = style.optJSONArray("layers") ?: JSONArray()
        var changed = false
        for (id in sources.keys().asSequence().toList()) {
            val source = sources.optJSONObject(id) ?: continue
            if (source.optString("type") != "vector") continue
            val location = source.optString("url").takeIf { it.startsWith(SCHEME) }?.removePrefix(SCHEME) ?: continue
            val drawn =
                (0 until layers.length())
                    .mapNotNull { layers.optJSONObject(it) }
                    .filter { it.optString("source") == id && it.has("source-layer") }
                    .map { it.optString("source-layer") }
                    .distinct()
            // The file is opened only for what the style does not already
            // say. A style that says it all (an annotated one) is rewritten
            // without the network.
            val known = source.has("minzoom") && source.has("maxzoom") && source.has(CHANGE_KEY)
            val change: Long
            if (known) {
                change = source.optLong(CHANGE_KEY)
            } else {
                val geoPackage = open(location)
                val available = GeoPackageVectorTiles.open(geoPackage, drawn)
                change = geoPackage.database.header.changeCounter
                for (skipped in available.skipped) {
                    reports.add(
                        if (geoPackage.geometryColumn(skipped.tableName) == null) {
                            "the GeoPackage at $location has no feature table named ${skipped.tableName}"
                        } else {
                            "GeoPackage table ${skipped.tableName} cannot be shown: ${skipped.reason}"
                        },
                    )
                }
                // The style's own range wins: it may stop short of the
                // tables on purpose.
                if (!source.has("minzoom")) source.put("minzoom", available.minZoom)
                if (!source.has("maxzoom")) source.put("maxzoom", available.maxZoom)
                val bounds = available.bounds
                if (!source.has("bounds") && bounds != null) {
                    source
                        .put(
                            "bounds",
                            JSONArray()
                                .put(bounds.west)
                                .put(bounds.south)
                                .put(bounds.east)
                                .put(bounds.north),
                        )
                }
                source.put(CHANGE_KEY, change)
                changed = true
            }
            if (template != null) {
                // Named after what the style draws, not what the file turned
                // out to have: the same either way an annotated style is
                // rewritten, with the file open or not.
                val token = tokenOf(location, drawn, change)
                source.remove("url")
                // Not a key a map knows: it is for [annotate]'s readers only.
                source.remove(CHANGE_KEY)
                source.put("tiles", JSONArray().put(template(token)))
                changed = true
            }
        }
        return if (changed) style.toString() else styleJson
    }

    /** Whether [url] is one of the tiles [rewrite] made. */
    fun owns(url: String): Boolean = url.startsWith(INTERNAL_SCHEME)

    /**
     * The tile [url] names; null when nothing is there.
     *
     * @throws IOException when it cannot be read now
     */
    fun tile(url: String): ByteArray? = tileAt(url.removePrefix(INTERNAL_SCHEME))

    /**
     * Answers a request under the files route [rewriteServedBy] named:
     * `geopackage/<token>/<z>/<x>/<y>.mvt`. Null for anything else, and where
     * nothing is.
     */
    fun servedFile(relativePath: String): ByteArray? {
        if (!relativePath.startsWith("$SERVED_DIR/")) return null
        return tileAt(relativePath.removePrefix("$SERVED_DIR/").removeSuffix(".mvt"))
    }

    /** `<token>/<z>/<x>/<y>` */
    private fun tileAt(path: String): ByteArray? {
        val parts = path.split('/')
        if (parts.size != 4) throw IOException("not a GeoPackage tile: $path")
        val z = parts[1].toIntOrNull() ?: return null
        val x = parts[2].toIntOrNull() ?: return null
        val y = parts[3].toIntOrNull() ?: return null
        val entry = served[parts[0]] ?: throw IOException("unknown GeoPackage tiles ${parts[0]}")
        val tiles =
            entry.tiles ?: synchronized(entry) {
                entry.tiles ?: GeoPackageVectorTiles.open(open(entry.location), entry.tables).also { entry.tiles = it }
            }
        return tiles.getTile(z, x, y, entry.tables).takeIf { it.isNotEmpty() }
    }

    private fun tokenOf(
        location: String,
        tables: List<String>,
        change: Long,
    ): String {
        val key = "$location\u0000${tables.joinToString("\u0000")}\u0000$change"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        val token = digest.take(8).joinToString("") { "%02x".format(it) }
        served.putIfAbsent(token, Served(location, tables))
        return token
    }

    /**
     * The feature a click at a point hits among the `geopackage://` sources
     * of [styleJson]: the style's layers from the top (the last drawn) down,
     * each feature table once, a layer with `visibility: none` skipped; in a
     * table, the last row hit (drawn on top). Null when nothing is hit.
     *
     * Only the R-tree nodes and rows near the point are read, from the same
     * opened file the tiles are cut from. Reads block: call it off the main
     * thread.
     *
     * js-vectortile's `geoPackageFeatureAt` is the same on the web.
     *
     * @param zoom the camera's zoom
     * @throws IOException when a file cannot be read now
     */
    fun featureAt(
        styleJson: String,
        longitude: Double,
        latitude: Double,
        zoom: Double,
        tolerancePx: Double = VECTOR_TILE_CLICK_TOLERANCE_PX,
    ): VectorTileFeature? {
        if (!mayName(styleJson)) return null
        val style = JSONObject(styleJson)
        val sources = style.optJSONObject("sources") ?: return null
        val layers = style.optJSONArray("layers") ?: return null
        val seen = HashSet<String>()
        for (i in layers.length() - 1 downTo 0) {
            val layer = layers.optJSONObject(i) ?: continue
            val name = layer.opt("source") as? String ?: continue
            val table = layer.opt("source-layer") as? String ?: continue
            if (layer.optJSONObject("layout")?.opt("visibility") == "none") continue
            val source = sources.optJSONObject(name) ?: continue
            if (source.optString("type") != "vector") continue
            val location = source.optString("url").takeIf { it.startsWith(SCHEME) }?.removePrefix(SCHEME) ?: continue
            val key = "$location\u0000${table.lowercase()}"
            if (!seen.add(key)) continue
            val featureTable = featureTable(location, table) ?: continue
            val top = featureTable.featuresAt(longitude, latitude, zoom, tolerancePx).lastOrNull() ?: continue
            return VectorTileFeature(sourceLayer = featureTable.tableName, id = top.id, properties = top.properties)
        }
        return null
    }

    /** Feature tables opened for [featureAt], by location and lower-cased name; null for one that cannot be. */
    private val featureTables = ConcurrentHashMap<String, Optional<GeoPackageFeatureTable>>()

    private fun featureTable(
        location: String,
        table: String,
    ): GeoPackageFeatureTable? {
        val key = "$location\u0000${table.lowercase()}"
        featureTables[key]?.let { return it.orElse(null) }
        val geoPackage = open(location)
        val name = geoPackage.featureTables().firstOrNull { it.tableName.equals(table, ignoreCase = true) }?.tableName
        val opened =
            try {
                name?.let { geoPackage.featureTable(it) }
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                // A table the map cannot show (a projection it cannot draw) has nothing to hit.
                null
            }
        featureTables.putIfAbsent(key, Optional.ofNullable(opened))
        return opened
    }

    private fun open(location: String): GeoPackage {
        opened[location]?.let { return it }
        val geoPackage =
            try {
                GeoPackage.open(location, headers)
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("the GeoPackage at $location could not be opened: ${e.message}", e)
            }
        val raced = opened.putIfAbsent(location, geoPackage)
        if (raced != null) {
            geoPackage.close()
            return raced
        }
        return geoPackage
    }

    override fun close() {
        opened.values.forEach { runCatching { it.close() } }
        opened.clear()
        served.clear()
        featureTables.clear()
    }

    companion object {
        const val SCHEME = "geopackage://"
        private const val INTERNAL_SCHEME = "mcgeopackage://"
        private const val SERVED_DIR = "geopackage"

        /** Where [annotate] writes the file's change counter. */
        private const val CHANGE_KEY = "mapconductor:geopackage-change"

        /**
         * Whether [styleJson] may name a GeoPackage; cheap, and may say yes
         * wrongly. Looks for the scheme without its slashes: a style that has
         * been through `JSONObject.toString()` writes them as `\/`.
         */
        fun mayName(styleJson: String): Boolean = styleJson.contains("geopackage:")
    }
}
