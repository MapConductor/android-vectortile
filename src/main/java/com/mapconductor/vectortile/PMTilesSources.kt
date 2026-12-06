package com.mapconductor.vectortile

import com.mapconductor.pmtiles.HttpRangeSource
import com.mapconductor.pmtiles.PMTilesArchive
import com.mapconductor.pmtiles.PMTilesByteSource
import com.mapconductor.pmtiles.PMTilesTileType
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * The PMTiles archives a style reads from, and the style rewritten to name
 * their tiles.
 *
 * A style says `"url": "pmtiles://https://…/file.pmtiles"` -- the form
 * MapLibre uses -- or puts `pmtiles://<archive>/{z}/{x}/{y}` in `tiles`.
 * Neither the renderer here nor every map that draws a style itself knows
 * that scheme: they ask for tiles by URL. So each such source is opened here,
 * its zoom range and bounds are copied from the archive's header, and its
 * tiles become a template this class answers -- [INTERNAL_SCHEME] for the
 * renderer ([rewrite]), the local tile server for a map ([rewriteServedBy]).
 *
 * Archives are kept by location, so a restyle that names the same file reads
 * it with the directories already loaded. A location becomes a short token in
 * URLs, which keeps slashes and colons out of paths.
 */
internal class PMTilesSources(
    private val headers: Map<String, String>,
) : Closeable {
    private val archives = ConcurrentHashMap<String, PMTilesArchive>()
    private val locations = ConcurrentHashMap<String, String>()

    /**
     * [styleJson] with its PMTiles sources read by [tile]. Opens archives not
     * yet open, which reads their headers: call it off the main thread. The
     * style comes back unchanged when it names no archive.
     *
     * @throws IOException when an archive cannot be opened, or holds images
     */
    fun rewrite(styleJson: String): String = rewrite(styleJson) { token -> "$INTERNAL_SCHEME$token/{z}/{x}/{y}" }

    /**
     * [styleJson] with its PMTiles sources served under [filesUrl], for a map
     * that draws the style itself; [servedFile] answers the requests.
     */
    fun rewriteServedBy(
        styleJson: String,
        filesUrl: String,
    ): String = rewrite(styleJson) { token -> "$filesUrl/$SERVED_DIR/$token/{z}/{x}/{y}.mvt" }

    /**
     * [styleJson] with each PMTiles source's zoom range and bounds written
     * in from its archive's header, and the `pmtiles://` URL left as it is.
     *
     * What an offline package keeps: a style like this is rewritten later
     * without opening the archive, which on a device with no network is
     * the difference between a map and an error.
     */
    fun annotate(styleJson: String): String = rewrite(styleJson, template = null)

    private fun rewrite(
        styleJson: String,
        template: ((token: String) -> String)?,
    ): String {
        if (!mayName(styleJson)) return styleJson
        val style = JSONObject(styleJson)
        val sources = style.optJSONObject("sources") ?: return styleJson
        var changed = false
        for (id in sources.keys().asSequence().toList()) {
            val source = sources.optJSONObject(id) ?: continue
            if (source.optString("type") != "vector") continue
            val location = locationOf(source) ?: continue
            val token = tokenOf(location)
            // The archive is opened -- read -- only for what the style does
            // not already say. A style that says it all (an annotated one)
            // is rewritten without the network.
            if (!source.has("minzoom") || !source.has("maxzoom") || !source.has("bounds")) {
                val header = open(token).header
                if (header.tileType != PMTilesTileType.MVT) {
                    throw IOException(
                        "source \"$id\" is a ${header.tileType} archive; a vector source needs MVT tiles",
                    )
                }
                // The style's own range wins: it may stop short of the archive
                // on purpose. Without one, the archive says what it has, and
                // beyond its deepest zoom its deepest tiles are over-zoomed.
                if (!source.has("minzoom")) source.put("minzoom", header.minZoom)
                if (!source.has("maxzoom")) source.put("maxzoom", header.maxZoom)
                if (!source.has("bounds")) {
                    source.put(
                        "bounds",
                        JSONArray()
                            .put(header.minLongitude)
                            .put(header.minLatitude)
                            .put(header.maxLongitude)
                            .put(header.maxLatitude),
                    )
                }
                changed = true
            }
            if (template != null) {
                source.remove("url")
                source.put("tiles", JSONArray().put(template(token)))
                changed = true
            }
        }
        return if (changed) style.toString() else styleJson
    }

    /** Whether [url] is one of the tiles [rewrite] made. */
    fun owns(url: String): Boolean = url.startsWith(INTERNAL_SCHEME)

    /** Whether [url] is read from the device, quickly enough to answer in place. */
    fun isLocal(url: String): Boolean {
        if (!owns(url)) return false
        val location = locations[url.removePrefix(INTERNAL_SCHEME).substringBefore('/')] ?: return false
        return !location.startsWith("http://") && !location.startsWith("https://")
    }

    /**
     * The tile [url] names, decompressed; null when the archive has none.
     *
     * @throws IOException when it cannot be read now
     */
    fun tile(url: String): ByteArray? = tileAt(url.removePrefix(INTERNAL_SCHEME))

    /**
     * Answers a request under the files route [rewriteServedBy] named:
     * `pmtiles/<token>/<z>/<x>/<y>.mvt`. Null for anything else, and where
     * the archive has no tile.
     */
    fun servedFile(relativePath: String): ByteArray? {
        if (!relativePath.startsWith("$SERVED_DIR/")) return null
        return tileAt(relativePath.removePrefix("$SERVED_DIR/").removeSuffix(".mvt"))
    }

    /** `<token>/<z>/<x>/<y>` */
    private fun tileAt(path: String): ByteArray? {
        val parts = path.split('/')
        if (parts.size != 4) throw IOException("not a PMTiles tile: $path")
        val z = parts[1].toIntOrNull() ?: return null
        val x = parts[2].toIntOrNull() ?: return null
        val y = parts[3].toIntOrNull() ?: return null
        return open(parts[0]).getTile(z, x, y)
    }

    private fun tokenOf(location: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(location.toByteArray())
        val token = digest.take(8).joinToString("") { "%02x".format(it) }
        locations[token] = location
        return token
    }

    private fun open(token: String): PMTilesArchive {
        archives[token]?.let { return it }
        val location = locations[token] ?: throw IOException("unknown PMTiles archive $token")
        val opened = PMTilesArchive.open(sourceFor(location))
        val raced = archives.putIfAbsent(token, opened)
        if (raced != null) {
            opened.close()
            return raced
        }
        return opened
    }

    private fun sourceFor(location: String): PMTilesByteSource =
        if (location.startsWith("http://") || location.startsWith("https://")) {
            HttpRangeSource(location, headers)
        } else {
            PMTilesByteSource.of(location)
        }

    override fun close() {
        archives.values.forEach { runCatching { it.close() } }
        archives.clear()
    }

    companion object {
        const val SCHEME = "pmtiles://"
        private const val INTERNAL_SCHEME = "mcpmtiles://"
        private const val SERVED_DIR = "pmtiles"

        /**
         * Whether [styleJson] may name an archive; cheap, and may say yes
         * wrongly. Looks for the scheme without its slashes: a style that has
         * been through `JSONObject.toString()` writes them as `\/`.
         */
        fun mayName(styleJson: String): Boolean = styleJson.contains("pmtiles:")

        /**
         * Where the archive of a vector [source] is, or null when it is not
         * read from one.
         */
        fun locationOf(source: JSONObject): String? {
            source.optString("url").takeIf { it.startsWith(SCHEME) }?.let {
                return it.removePrefix(SCHEME)
            }
            val tiles = source.optJSONArray("tiles") ?: return null
            if (tiles.length() != 1) return null
            val template = tiles.optString(0)
            if (!template.startsWith(SCHEME)) return null
            return template
                .removePrefix(SCHEME)
                .removeSuffix(".mvt")
                .removeSuffix(".pbf")
                .removeSuffix("/{z}/{x}/{y}")
        }
    }
}
