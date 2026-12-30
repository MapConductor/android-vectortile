package com.mapconductor.vectortile

import com.mapconductor.core.tileserver.TileProviderInterface
import com.mapconductor.core.tileserver.TileRequest
import org.json.JSONArray
import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Semaphore
import kotlin.math.roundToInt
import android.util.Log
import android.util.LruCache

/**
 * Renders a MapLibre vector style to raster tiles, for map backends that cannot
 * display a vector style themselves.
 *
 * Register it with `TileServerRegistry.get()` and point a
 * [com.mapconductor.core.raster.RasterLayerSource.UrlTemplate] at the resulting
 * route — which is what [VectorTileLayer] does for you.
 *
 * Network I/O happens here rather than in the native library, so the app's own
 * HTTP behaviour keeps applying: [headers] covers auth tokens, and swapping
 * [fetchTile] hands over completely.
 */
class VectorTileProvider private constructor(
    private val renderer: VectorTileRenderer,
    private val tileSize: Int,
    private val renderScale: Int,
    private val headers: Map<String, String>,
    private val fetchTile: (String) -> ByteArray?,
    /**
     * Answers from the device, at once: an offline package. Asked on the
     * calling thread before a fetch is queued, so it never waits behind the
     * network. Null for none.
     */
    private val localTile: ((String) -> ByteArray?)?,
    /**
     * How a source that is not on the device is fetched when the answer's
     * validators are wanted -- the built-in HTTP when [fetchTile] is too.
     * Null hands misses to [fetchTile].
     */
    private val missFetch: ConditionalFetch?,
    /** How a kept source is asked about once stale. Null keeps it as it is. */
    private val revalidate: ConditionalFetch?,
    cacheBytes: Int,
    private val diskCache: TileDiskCache?,
    private val glyphCache: StyleAssetCache?,
    private val spriteCache: StyleAssetCache?,
    styleJson: String,
    /** Null when rendering on the CPU. */
    private val gpu: GpuTileRasterizer?,
    /** The PMTiles archives and GeoPackages the style reads from; empty when it names none. */
    private val pmtiles: StyleArchives,
) : TileProviderInterface,
    Closeable {
    private val groundResolution = tileSize * renderScale

    /** Where rasterisation actually happens, after any fallback. */
    val renderMode: RenderMode = if (gpu != null) RenderMode.GPU else RenderMode.CPU

    /**
     * Called when glyphs have arrived that tiles already drawn were missing.
     *
     * Not the normal path. A tile waits for the ranges its labels need (up to
     * [dataWaitMs]) and is answered once, labels and all; this fires only for
     * tiles that gave up waiting -- a range slower than that, or a sprite
     * sheet still on its way. The layer refetches; nothing here can make the
     * map do that on its own.
     */
    @Volatile
    var onGlyphsLoaded: (() -> Unit)? = null

    /**
     * Called when source tiles have arrived that tiles already drawn were
     * missing, or when a kept source turned out to have changed on the server.
     *
     * Not the normal path either. A tile waits for its sources (up to
     * [dataWaitMs]) and is answered once; this fires only for tiles that were
     * drawn short because a source took longer than that, and for the rare
     * revalidation that brings new bytes. Both halves (ground and labels) are
     * worth redrawing then; the layer refetches.
     */
    @Volatile
    var onSourcesLoaded: (() -> Unit)? = null

    private val gpuRenderCount =
        java.util.concurrent.atomic
            .AtomicLong()
    private val gpuFallbackCount =
        java.util.concurrent.atomic
            .AtomicLong()

    /**
     * Tiles actually drawn by the GPU, and tiles that fell back to the CPU.
     *
     * Worth exposing rather than keeping internal: [renderMode] only says a GL
     * context was obtained, and a path that quietly falls back on every tile
     * looks exactly like a working one from the outside.
     */
    val gpuRenders: Long get() = gpuRenderCount.get()
    val gpuFallbacks: Long get() = gpuFallbackCount.get()

    private var sourceDiskCache: SourceTileCache? = null
    private var revalidator: SourceRevalidator? = null

    /**
     * The kept sources' change count, in every rendered tile's key: a tile
     * drawn from a source that has since changed must stop being served.
     */
    @Volatile
    private var sourceEpoch: Long = 0

    /**
     * Identifies the style for disk cache keys. Content-addressed, so a
     * restyle misses rather than needing explicit invalidation.
     */
    @Volatile
    private var styleKey: String = TileDiskCache.digest(styleJson)

    /** Glyph URLs already claimed, so concurrent tiles fetch each once. */
    private val requestedGlyphs = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Bumped when glyphs arrive, so tiles drawn before them stop being served. */
    private val glyphGeneration =
        java.util.concurrent.atomic
            .AtomicInteger()

    /** Set while a notification is already scheduled, so a burst sends one. */
    private val glyphNotifyPending =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /**
     * How long to let a burst of ranges settle before telling the layer.
     *
     * A viewport's worth arrives within a second or two of each other, and
     * notifying per range would redraw every visible tile dozens of times to
     * reach the same picture.
     */
    private val glyphNotifyQuietMs = 400L

    /**
     * How long to keep waiting while ranges are still in flight.
     *
     * The quiet window alone was not enough. Ranges do not arrive in one
     * burst: six threads each take 0.4 to 1.3 seconds per range and a low
     * zoom wants dozens, so arrivals are spread over many seconds and the
     * 400ms window closed between them again and again. Every close was a
     * handover, and a handover redraws every visible tile — that steady
     * two-per-second replacement was the flicker. So the window is held open
     * while any fetch is outstanding, and the whole viewport's labels appear
     * in one go. The cap is there because a range that never answers must not
     * hold the labels back forever.
     */
    private val glyphNotifyMaxWaitMs = 10_000L

    /**
     * Whether any tile has been drawn short of glyphs since the last handover.
     *
     * Panning turns up new labels, which fetch new ranges, which used to hand
     * the whole viewport over again -- the generation reached 81 in half a
     * minute of use, and each handover refetched and redrew everything on
     * screen at roughly 0.6 to 0.9 seconds a tile. Most of those handovers
     * changed nothing: the ranges had arrived before anything needed them.
     */
    private val provisionalSinceHandover =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /**
     * Fetches source tiles, several at a time.
     *
     * Sized for the whole worker pool, not for one tile: eight tiles render at
     * once and each plan is nine fetches, and when this pool held nine threads
     * the whole screen fetched through one tile's worth of bandwidth --
     * measured concurrency across a cold screen was 1.2 with eight workers
     * available. The threads spend their lives blocked on sockets, so they are
     * cheap to hold.
     */
    private val sourceFetchers =
        java.util.concurrent.Executors.newFixedThreadPool(32) { runnable ->
            Thread(runnable, "mc-tiles").apply { isDaemon = true }
        }

    /**
     * Source fetches under way, so the nine tiles that all want the same
     * neighbour share one download instead of racing nine.
     */
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, Flight>()

    /** What became of one source: its bytes, or why there are none. */
    private class SourceOutcome(
        val bytes: ByteArray?,
        /** Not an answer -- offline, or the fetch failed -- so not to be kept. */
        val unavailable: Boolean = false,
    )

    /**
     * One source being fetched, and who still wants it.
     *
     * A tile that is still waiting, or one drawn without it that wants to be
     * redrawn when it lands, holds it. A tile the map gave up on lets go, and
     * a fetch nobody holds by the time a thread reaches it is not made -- a
     * fling abandons screens of tiles, and their downloads would otherwise
     * still queue in front of the ones on screen.
     */
    private class Flight {
        val result = java.util.concurrent.CompletableFuture<SourceOutcome>()
        private var holders = 0
        private var abandoned = false

        @Synchronized
        fun join(): Boolean {
            if (abandoned) return false
            holders++
            return true
        }

        @Synchronized
        fun leave() {
            holders--
        }

        @Synchronized
        fun abandonIfUnwanted(): Boolean {
            if (holders > 0) return false
            abandoned = true
            return true
        }
    }

    /** A source a tile is waiting on; [flight] is set while the tile holds a fetch. */
    private class Pending(
        val future: java.util.concurrent.CompletableFuture<SourceOutcome>,
        val flight: Flight?,
    )

    /** Fetches drawn-short tiles are waiting on, so the handover can wait for quiet. */
    private val awaitedSources =
        java.util.concurrent.atomic
            .AtomicInteger()

    /** Set while a source handover is already scheduled, so a burst sends one. */
    private val sourcesNotifyPending =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /** Whether a tile has been drawn short of sources since the last source handover. */
    private val drawnShortSinceHandover =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /** Whether a kept source changed since the last source handover. */
    private val sourcesChangedSinceHandover =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /** Glyph fetches queued or running, so the notify can wait for quiet. */
    private val glyphsInFlight =
        java.util.concurrent.atomic
            .AtomicInteger()

    /**
     * Fetches glyph ranges off the tile threads.
     *
     * One range is a round trip of 0.4 to 1.3 seconds and a tile at low zoom
     * wants dozens. Tiles wait for theirs now (see [loadGlyphs]), so the
     * ranges a viewport wants have to be in flight together: sixteen at a
     * time, where six put sixty-nine ranges at thirteen seconds.
     */
    private val glyphFetchers =
        java.util.concurrent.Executors.newFixedThreadPool(16) { runnable ->
            Thread(runnable, "mc-glyphs").apply { isDaemon = true }
        }

    /**
     * Glyph ranges on their way, so every tile that wants one waits on the
     * same fetch. Completed and removed when the fetch ends, however it ends.
     */
    private val glyphFlights =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Unit>>()

    /**
     * Done once the sprite sheet is in, or known not to be coming. Tiles with
     * icons wait on it rather than being drawn with holes and handed over.
     */
    private val spriteSettled = java.util.concurrent.CompletableFuture<Unit>()

    /**
     * How long a tile waits for what it has to fetch -- sources, glyph ranges,
     * the sprite sheet -- before it is drawn with what it has.
     *
     * A variable only so tests can shorten it; see [DATA_WAIT_MS].
     */
    @Volatile
    internal var dataWaitMs: Long = DATA_WAIT_MS

    /** True when the style names no glyph source, so labels can never draw. */
    private val glyphsUnavailable: Boolean = renderer.glyphsUrlTemplate() == null

    /**
     * Open once the ranges kept from earlier runs are back in the store.
     *
     * A tile drawn before that has no labels on it and has to be handed over
     * later, which is the thing this is here to avoid, so the first render
     * waits -- but only for reads of a few small local files, and only up to
     * [GLYPH_WARM_WAIT_MS] so a slow disk cannot hold the map up.
     */
    private val glyphsWarmed = java.util.concurrent.CountDownLatch(1)

    init {
        Log.i(TAG, "rasterising on ${rendererDescription()}")
        val cache = glyphCache
        if (cache == null && !renderer.needsSprite()) {
            glyphsWarmed.countDown()
            spriteSettled.complete(Unit)
        } else {
            Thread({
                val started = System.nanoTime()
                val loaded =
                    if (cache == null || glyphsUnavailable) {
                        0
                    } else {
                        runCatching { cache.warm { renderer.addGlyphs(it) } }.getOrDefault(0)
                    }
                // The sprite is looked for here too, because unlike glyphs its
                // URLs come from the style: a sheet that is already on disk can
                // be in place before the first tile rather than after it.
                val icons = runCatching { loadSpriteFromDisk() }.getOrDefault(0)
                glyphsWarmed.countDown()
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    val ms = (System.nanoTime() - started) / 1_000_000
                    Log.d(TAG, "loaded $loaded glyph ranges and $icons icons from disk in ${ms}ms")
                }
                // Only then the network, so a cold start does not hold the
                // first tile behind two more round trips.
                try {
                    fetchSpriteIfMissing()
                } finally {
                    spriteSettled.complete(Unit)
                }
            }, "mc-style-assets").apply { isDaemon = true }.start()
        }
    }

    /** The style's sprite pair, or null when it names none. */
    private fun spriteUrls(): Pair<String, String>? {
        val urls = runCatching { renderer.spriteUrls(1) }.getOrDefault(emptyList())
        return if (urls.size == 2) urls[0] to urls[1] else null
    }

    /** Returns how many icons were loaded, 0 when the pair is not on disk. */
    private fun loadSpriteFromDisk(): Int {
        if (closed || !renderer.needsSprite()) return 0
        val (indexUrl, imageUrl) = spriteUrls() ?: return 0
        val index = spriteCache?.get(indexUrl) ?: return 0
        val image = spriteCache.get(imageUrl) ?: return 0
        return runCatching { renderer.addSprite(index.decodeToString(), image) }
            .onFailure { Log.w(TAG, "cached sprite would not parse; refetching", it) }
            .getOrDefault(0)
    }

    /**
     * Fetches the sheet once, and hands the drawn tiles over when it lands.
     *
     * The same machinery as a glyph range, for the same reason: tiles drawn
     * before the sheet arrived have holes where their icons belong.
     */
    private fun fetchSpriteIfMissing() {
        if (closed || !renderer.needsSprite()) return
        val (indexUrl, imageUrl) = spriteUrls() ?: return
        val index = runCatching { fetchTile(indexUrl) }.getOrNull()
        val image = runCatching { fetchTile(imageUrl) }.getOrNull()
        if (index == null || image == null || index.isEmpty() || image.isEmpty()) {
            Log.w(TAG, "sprite unavailable: $indexUrl")
            return
        }
        val icons =
            runCatching { renderer.addSprite(index.decodeToString(), image) }
                .onFailure { Log.w(TAG, "sprite would not parse: $indexUrl", it) }
                .getOrDefault(0)
        if (icons <= 0) return
        spriteCache?.put(indexUrl, index)
        spriteCache?.put(imageUrl, image)
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "sprite sheet in: $icons icons")
        }
        onGlyphsArrived()
    }

    /**
     * Source tiles keyed by URL.
     *
     * Not an optimisation detail: neighbouring target tiles routinely need the
     * same source tile — always, once overzoom kicks in, where one magnified
     * ancestor serves 16 targets — and a map asks for a whole viewport at once.
     */
    private val cache =
        object : LruCache<String, ByteArray>(cacheBytes) {
            // Sized in bytes, not entries. Counting entries is the default and
            // it is wrong here: a basemap tile is 150-300 KB, so a few hundred
            // entries is tens of megabytes, and the native allocator aborts the
            // host process when it runs out — `catch_unwind` cannot save it.
            override fun sizeOf(
                key: String,
                value: ByteArray,
            ): Int = value.size
        }

    /**
     * Caps concurrent rasterisation.
     *
     * The tile server will happily run eight requests at once, but each render
     * holds a decoded tile and a full pixmap, and on a mid-range device eight
     * at a time both exhausts memory and thrashes the CPU — measured render
     * times climbed from 235 ms to 1790 ms purely from contention.
     */
    private val renderSlots =
        Semaphore(
            maxOf(1, Runtime.getRuntime().availableProcessors() / 2),
            true,
        )

    /**
     * Bounds only GPU input packing and native tessellation.
     *
     * The Pixel 5a gains little throughput from its seventh and eighth
     * simultaneous preparation, while latency and memory rise sharply. Six
     * slots also let its six street-zoom viewport tiles start immediately;
     * only excess/fallback work queues. This is deliberately separate from
     * [renderSlots]: labels must not wait behind geometry that will later
     * serialize on the GL thread anyway.
     */
    private val gpuPrepareSlots =
        Semaphore(
            minOf(6, maxOf(1, Runtime.getRuntime().availableProcessors() - 1)),
            true,
        )

    /** URLs known to hold nothing, so a missing tile is not re-requested. */
    private val empties = java.util.Collections.synchronizedSet(HashSet<String>())

    @Volatile
    private var closed = false

    /** Which rasteriser to use. */
    enum class RenderMode {
        /** `tiny-skia`, on the calling thread. Always available. */
        CPU,

        /**
         * OpenGL ES. Roughly 3x faster on a mid-range device and, more to the
         * point, moves the drawing off the CPU that the map SDK and the app
         * are already competing for.
         *
         * Output is not bit-identical to [CPU]: anti-aliasing comes from MSAA
         * rather than analytic coverage, which measured at 0.39% of pixels
         * differing on a dense street tile, all of it on thin-line edges.
         */
        GPU,

        /** [GPU] where a context can be created, otherwise [CPU]. */
        AUTO,
    }

    companion object {
        private const val TAG = "VectorTileProvider"
        const val DEFAULT_TILE_SIZE: Int = 512

        /**
         * Source tile cache budget, in bytes.
         *
         * Raised when tiles started fetching their neighbours: the working set
         * for a screen went from the tiles on it to those plus the ring around
         * them, and at low zoom a tile is most of a megabyte. Too small a
         * cache here does not lose the picture, it re-fetches it.
         */
        const val DEFAULT_CACHE_BYTES: Int = 48 * 1024 * 1024

        /** Rendered tile disk cache budget, in bytes. */
        const val DEFAULT_DISK_CACHE_BYTES: Long = 64L * 1024 * 1024

        /** Source MVT disk cache budget, in bytes. */
        private const val DEFAULT_SOURCE_CACHE_BYTES: Long = 128L * 1024 * 1024

        /**
         * Glyph range disk cache budget, in bytes.
         *
         * Measured rather than guessed: one screen of Tokyo wants 69 ranges
         * and they average 150KB each, so a single view is already 10MB. At
         * 8MB the sweep threw away exactly what the next launch was about to
         * ask for -- 43 of the 69 survived and the map still spent 3.4
         * seconds unlabelled. This holds roughly 200 ranges, which is a
         * couple of scripts' worth of roaming.
         */
        const val DEFAULT_GLYPH_CACHE_BYTES: Long = 32L * 1024 * 1024

        /**
         * Sprite sheet disk cache budget, in bytes.
         *
         * A style has one sheet, and a large one is a few hundred kilobytes;
         * the room is for the handful of styles an app switches between.
         */
        const val DEFAULT_SPRITE_CACHE_BYTES: Long = 4L * 1024 * 1024

        /**
         * How long a tile waits for the stored ranges to be read back.
         *
         * Reading them is local and takes milliseconds; the limit is only so
         * that a wedged filesystem costs a mute first tile rather than a map
         * that never draws.
         */
        private const val GLYPH_WARM_WAIT_MS: Long = 1_500
        private const val STAT_MEMORY = 0
        private const val STAT_DISK = 1
        private const val STAT_NETWORK = 2
        private const val STAT_SHARED = 3
        private const val STAT_CANCELLED = 4
        private const val STAT_QUEUE_MS = 5
        private const val STAT_BLOCKED = 6
        private const val STAT_LOCAL = 7
        private const val STAT_COUNT = 8

        /**
         * How long a tile waits for what has to come over the network -- its
         * sources, the glyph ranges its labels use, the sprite sheet.
         *
         * Each tile is answered once, complete: drawing it early and handing
         * the whole layer over when the rest landed made every zoom show its
         * tiles and then load them all again. So a tile waits, and only past
         * this is it drawn with what it has and redrawn when the rest lands
         * (see [onSourcesLoaded], [onGlyphsLoaded]).
         *
         * What the device holds never waits on this: a package or kept source
         * is read on the asking thread, so on a Wi-Fi that answers nothing the
         * downloaded area still draws at once. The bound is for the network,
         * and it sits under the fetch's own fifteen-second timeout so a dead
         * connection costs a tile drawn short, not a map that never draws.
         */
        internal const val DATA_WAIT_MS: Long = 10_000

        /** Tiles kept between [prepare] and their render; see [prepared]. */
        private const val MAX_PREPARED = 64
        private const val AWAIT_SLICE_NANOS: Long = 50_000_000

        /**
         * The least grain the label overlay is drawn at, as a multiple of the
         * tile size.
         *
         * Two, because a glyph drawn at one-to-one arrives at the eye
         * stretched to blur, and labels are the one thing on a map read as
         * shapes. On a screen denser than this, [renderScale] already asks
         * for those pixels and this adds nothing -- the larger of the two
         * wins, not the product. The image covers the same ground either
         * way; only its grain changes.
         *
         * Matches `VectorTileProvider.labelResolution` on iOS.
         */
        private const val LABEL_RESOLUTION = 2

        /**
         * The display's own pixels per style pixel, for when the caller does
         * not say.
         *
         * `Resources.getSystem()` rather than a `Context`: this module does not
         * hold one, and the default display's density is what a map fills the
         * screen with. A Compose host has a better answer — `LocalDensity` —
         * and [VectorTileLayer] passes it.
         */
        private fun displayRenderScale(): Int =
            android.content.res.Resources
                .getSystem()
                .displayMetrics
                .density
                .roundToInt()
                .coerceAtLeast(1)

        /**
         * @param styleJson a MapLibre style document
         * @param renderScale image pixels drawn per style pixel. Null follows the
         *   display's own density, which is what stops a 3x screen stretching
         *   every tile; the geographic size of a tile does not change either way.
         * @param headers sent with every source tile request
         * @param fetchTile overrides fetching entirely; return null for "no tile"
         * @param localTile answers from the device -- an offline package's
         *   [OfflinePackage.Fetcher.local]. Asked first, on the calling thread,
         *   so what is on the device is never queued behind the network.
         * @param revalidate how a source kept in [diskCacheDir] is asked about
         *   once stale (a day, or the server's `max-age`). It is drawn from the
         *   cache either way; this only refreshes it. Defaults to plain HTTP
         *   with [headers] when [fetchTile] is not given; with a [fetchTile]
         *   and no [revalidate], kept sources are not asked about, because
         *   asking would go around the fetch the app put in charge.
         * @throws IllegalArgumentException if the style cannot be parsed
         */
        @JvmStatic
        @JvmOverloads
        fun create(
            styleJson: String,
            tileSize: Int = DEFAULT_TILE_SIZE,
            headers: Map<String, String> = emptyMap(),
            cacheBytes: Int = DEFAULT_CACHE_BYTES,
            diskCacheDir: File? = null,
            diskCacheBytes: Long = DEFAULT_DISK_CACHE_BYTES,
            renderMode: RenderMode = RenderMode.AUTO,
            renderScale: Int? = null,
            fetchTile: ((String) -> ByteArray?)? = null,
            localTile: ((String) -> ByteArray?)? = null,
            revalidate: ConditionalFetch? = null,
        ): VectorTileProvider {
            @Suppress("NAME_SHADOWING")
            val renderScale = (renderScale ?: displayRenderScale()).coerceAtLeast(1)
            // No upper bound on the scale itself -- iOS takes whatever the
            // screen reports and so does this -- but the image it implies has
            // to be a texture the GPU will accept.
            require(tileSize in 1..(8192 / maxOf(renderScale, LABEL_RESOLUTION))) {
                "tile size $tileSize at scale $renderScale exceeds the maximum texture size"
            }
            // The renderer needs the dp a tile covers, not the pixels a render
            // asks for: the label pass draws at twice the pixels, and the
            // style's sizes are screen units either way.
            // `pmtiles://` and `geopackage://` sources become tiles this
            // provider reads itself; the renderer only ever sees tile URLs.
            val pmtiles = StyleArchives(headers)

            @Suppress("NAME_SHADOWING")
            val styleJson =
                try {
                    pmtiles.rewrite(styleJson)
                } catch (error: Throwable) {
                    pmtiles.close()
                    throw IllegalArgumentException(
                        "a PMTiles or GeoPackage source could not be opened: ${error.message}",
                        error,
                    )
                }
            val renderer = VectorTileRenderer.create(styleJson, tileSize)
            val gpu =
                when (renderMode) {
                    RenderMode.CPU -> null
                    // AUTO and GPU both probe; AUTO falls back silently, GPU says
                    // so, because asking for the GPU and quietly getting the CPU
                    // is how a performance regression hides.
                    RenderMode.AUTO -> GpuTileRasterizer.createOrNull(tileSize * renderScale)
                    RenderMode.GPU ->
                        GpuTileRasterizer.createOrNull(tileSize * renderScale).also {
                            if (it == null) Log.w(TAG, "GPU requested but unavailable; using the CPU")
                        }
                }
            return VectorTileProvider(
                renderer = renderer,
                tileSize = tileSize,
                renderScale = renderScale,
                headers = headers,
                fetchTile = fetchTile ?: { url -> httpGet(url, headers) },
                localTile = localTile,
                missFetch = if (fetchTile == null) httpSourceFetch(headers) else null,
                revalidate = revalidate ?: if (fetchTile == null) httpSourceFetch(headers) else null,
                cacheBytes = cacheBytes,
                diskCache = diskCacheDir?.let { TileDiskCache(it, diskCacheBytes) },
                glyphCache =
                    diskCacheDir?.let {
                        StyleAssetCache(File(it, "glyphs"), DEFAULT_GLYPH_CACHE_BYTES)
                    },
                spriteCache =
                    diskCacheDir?.let {
                        StyleAssetCache(File(it, "sprites"), DEFAULT_SPRITE_CACHE_BYTES)
                    },
                styleJson = styleJson,
                gpu = gpu,
                pmtiles = pmtiles,
            ).apply { attachSourceCache(diskCacheDir?.let { File(it, "sources") }) }
        }

        internal fun httpGet(
            url: String,
            headers: Map<String, String>,
        ): ByteArray? {
            val connection = URL(url).openConnection() as HttpURLConnection
            var reuse = false
            return try {
                connection.requestMethod = "GET"
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                // Tiles are gzipped on the wire by most servers; the client
                // undoes that transparently when the header is left to it.
                headers.forEach(connection::setRequestProperty)
                when (val status = connection.responseCode) {
                    // A missing tile is normal at the edge of a source's coverage.
                    HttpURLConnection.HTTP_NOT_FOUND, HttpURLConnection.HTTP_NO_CONTENT -> {
                        connection.errorStream?.use { it.readBytes() }
                        reuse = true
                        null
                    }
                    in 200..299 -> {
                        val bytes = connection.inputStream.use { it.readBytes() }
                        // Draining the body to completion is what lets the
                        // socket go back to the pool.
                        reuse = true
                        bytes.takeIf { it.isNotEmpty() }
                    }
                    else -> {
                        connection.errorStream?.use { it.readBytes() }
                        reuse = true
                        throw java.io.IOException("tile fetch failed: $status $url")
                    }
                }
            } finally {
                // `disconnect()` tears the socket down instead of returning it
                // to the keep-alive pool. With a viewport's worth of tiles
                // going to one host, that means a fresh TLS handshake per
                // tile — so it is only used when the connection is already
                // unusable.
                if (!reuse) connection.disconnect()
            }
        }
    }

    /**
     * The credits this style's sources ask to be shown.
     *
     * These are not optional. A style is data under someone's licence, and the
     * sample basemap draws OpenStreetMap, whose licence requires the credit;
     * reading it out of the style and then not showing it is the one way this
     * layer can be used wrongly without anything looking wrong. May contain
     * HTML — the credit is normally a link to the licence.
     */
    fun attributions(): List<String> {
        val array = JSONArray(renderer.attributions())
        return (0 until array.length()).map { array.getString(it) }
    }

    /** Reasons the current style may not render as intended. */
    fun diagnostics(): List<String> {
        val array = JSONArray(renderer.diagnostics())
        return (0 until array.length()).map { array.getString(it) } + pmtiles.takeReports()
    }

    /** Describes the GL context in use, or "cpu" when rasterising on the CPU. */
    fun rendererDescription(): String = gpu?.describe() ?: "cpu"

    /**
     * Replaces the style. Fetched vector tiles stay valid — the geometry is
     * unchanged, only the paint applied to it — so recolouring costs a
     * re-rasterise and no network traffic.
     *
     * The caller still has to make the map drop its *raster* tiles; pass a new
     * `cacheKey` to `LocalTileServer.urlTemplate`.
     */
    fun setStyle(styleJson: String) {
        @Suppress("NAME_SHADOWING")
        val styleJson = pmtiles.rewrite(styleJson)
        renderer.setStyle(styleJson)
        // Rendered tiles are keyed by style, so the old ones simply stop being
        // found; there is nothing to invalidate.
        styleKey = TileDiskCache.digest(styleJson)
    }

    /** Keeps fetched sources under [directory], asked about again once stale. */
    private fun attachSourceCache(directory: File?) {
        val store = directory?.let { SourceTileCache(it, DEFAULT_SOURCE_CACHE_BYTES) } ?: return
        sourceDiskCache = store
        sourceEpoch = store.epoch
        revalidator =
            revalidate?.let { fetch ->
                SourceRevalidator(
                    cache = store,
                    fetch = fetch,
                    onChanged = { url, bytes ->
                        if (!closed) {
                            cache.put(url, bytes)
                            sourceEpoch = store.epoch
                            sourcesChangedSinceHandover.set(true)
                            onSourcesArrived()
                        }
                    },
                )
            }
    }

    override fun renderTile(request: TileRequest): ByteArray? = renderTile(request) { false }

    override fun renderTile(
        request: TileRequest,
        isCancelled: () -> Boolean,
    ): ByteArray? = renderTile(request, isCancelled, Content.FULL)

    override fun prepareTile(
        request: TileRequest,
        isCancelled: () -> Boolean,
    ) = prepare(request, isCancelled, Content.FULL)

    /** What one of this provider's routes serves. */
    private enum class Content { FULL, GEOMETRY, LABELS }

    /**
     * The style's geometry alone: fills, lines, patterns, no labels.
     *
     * Serve this and [labelTiles] as two stacked raster layers and the user
     * sees one map -- but the halves fail and refresh independently. Glyphs
     * arriving refresh only the transparent overlay, so the ground never
     * flashes; and the ground is drawn by the GPU while labels are drawn by
     * the CPU, in parallel rather than in line.
     */
    val geometryTiles: TileProviderInterface =
        object : TileProviderInterface {
            override fun renderTile(request: TileRequest): ByteArray? = renderTile(request, { false }, Content.GEOMETRY)

            override fun renderTile(
                request: TileRequest,
                isCancelled: () -> Boolean,
            ): ByteArray? = renderTile(request, isCancelled, Content.GEOMETRY)

            override fun prepareTile(
                request: TileRequest,
                isCancelled: () -> Boolean,
            ) = prepare(request, isCancelled, Content.GEOMETRY)
        }

    /** The labels and icons alone, on a transparent ground. */
    val labelTiles: TileProviderInterface =
        object : TileProviderInterface {
            override fun renderTile(request: TileRequest): ByteArray? = renderTile(request, { false }, Content.LABELS)

            override fun renderTile(
                request: TileRequest,
                isCancelled: () -> Boolean,
            ): ByteArray? = renderTile(request, isCancelled, Content.LABELS)

            override fun prepareTile(
                request: TileRequest,
                isCancelled: () -> Boolean,
            ) = prepare(request, isCancelled, Content.LABELS)
        }

    /**
     * A tile with everything it waited for, ready to draw -- or, in [hit],
     * already drawn.
     */
    private class Ready(
        val hit: ByteArray? = null,
        val tiles: List<ByteArray?> = emptyList(),
        val glyphs: Ink = Ink.COMPLETE,
        val drawnShortOfSources: Boolean = false,
        val completeKey: String? = null,
        val provisionalKey: String? = null,
        val groundKey: String = "",
        val fetchSummary: String = "",
    )

    /**
     * Tiles [prepare] got ready, waiting for the server to draw them. Bounded:
     * a tile the map abandoned between the two is never drawn, and its entry
     * goes when newer ones push it out.
     */
    private val prepared =
        object : LinkedHashMap<Pair<Content, TileRequest>, Ready>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Content, TileRequest>, Ready>?) =
                size > MAX_PREPARED
        }

    /**
     * Fetches what the tile needs -- its sources, its glyphs and sprite --
     * waiting for them, and keeps the result for [renderTile].
     *
     * The server calls this outside its render slots
     * ([TileProviderInterface.prepareTile]), so a tile waiting here on a
     * network that is not answering holds no slot, and a tile on the device
     * is not queued behind it. The render that follows does not wait again.
     */
    private fun prepare(
        request: TileRequest,
        isCancelled: () -> Boolean,
        content: Content,
    ) {
        if (closed) return
        val ready = gather(request, isCancelled, content) ?: return
        synchronized(prepared) { prepared[content to request] = ready }
    }

    private fun renderTile(
        request: TileRequest,
        isCancelled: () -> Boolean,
        content: Content,
    ): ByteArray? {
        if (closed) return null
        val ready =
            synchronized(prepared) { prepared.remove(content to request) }
                ?: gather(request, isCancelled, content)
                ?: return null
        ready.hit?.let { return it }

        // The last chance to bail. Past here the work is native and cannot be
        // interrupted, and it is the part that takes hundreds of milliseconds
        // -- a tile drawn for a viewport the map has left holds up the tiles
        // it is waiting for, because the render slots and the GL thread are
        // shared.
        if (isCancelled()) {
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                Log.d(TAG, "tile ${request.z}/${request.x}/${request.y} dropped before rendering")
            }
            return null
        }

        val tiles = ready.tiles
        val groundKey = ready.groundKey
        val drawnShortOfSources = ready.drawnShortOfSources
        val drawnShortOfGlyphs = ready.glyphs != Ink.COMPLETE
        val renderStarted = System.nanoTime()
        val keepGroundAs = if (drawnShortOfSources) null else groundKey
        val png =
            when (content) {
                Content.LABELS -> renderLabelTile(request, tiles, isCancelled)
                Content.FULL ->
                    groundRasters.get(groundKey)?.let { compositeLabels(request, it, tiles) }
                        ?: renderGroundTile(request, tiles, isCancelled, content, cacheGroundAs = keepGroundAs)
                Content.GEOMETRY -> renderGroundTile(request, tiles, isCancelled, content, cacheGroundAs = null)
            }
        val renderMs = (System.nanoTime() - renderStarted) / 1_000_000

        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(
                TAG,
                "tile ${request.z}/${request.x}/${request.y} content=$content " +
                    "render=${renderMs}ms bytes=${png?.size ?: 0} ${ready.fetchSummary}",
            )
        }
        // Only a tile that is still owed something makes a handover worth
        // having; one short of a range the server does not have is as
        // finished as it will get.
        if (ready.glyphs == Ink.AWAITED) provisionalSinceHandover.set(true)
        if (png != null && !drawnShortOfSources) {
            val store = if (drawnShortOfGlyphs) ready.provisionalKey else ready.completeKey
            if (store != null) diskCache?.put(store, png)
        }
        return png
    }

    /**
     * Everything before the drawing: the disk cache, then the sources, glyphs
     * and sprite the tile needs, waited for up to [dataWaitMs]. Null when the
     * tile was cancelled or the provider closed meanwhile.
     */
    private fun gather(
        request: TileRequest,
        isCancelled: () -> Boolean,
        content: Content,
    ): Ready? {
        // Two keys, because a rendered tile goes stale for one reason only:
        // it was drawn while some of its glyphs were still on the way. A tile
        // that had them all is finished, and no later arrival can change it,
        // so it is stored under a key with no generation in it and survives
        // every handover. Only the ones that were drawn short are tied to the
        // generation they were drawn at, and only they are redrawn.
        fun key(generation: String) =
            TileDiskCache.digest(
                styleKey,
                "$tileSize",
                // The renderer's own generation: a build that draws more
                // than the one that filled this cache must not serve its
                // tiles.
                "v${VectorTileRenderer.OUTPUT_VERSION}",
                // Drawn from sources that may since have changed; see
                // [SourceTileCache.epoch].
                "src$sourceEpoch",
                generation,
                // Both halves are drawn at a scale the display chose, so a
                // tile from one screen must never be served to another --
                // nothing else about the key says how many pixels it holds.
                "scale$renderScale",
                "${request.z}/${request.x}/${request.y}",
            )

        val completeKey =
            diskCache?.let {
                when (content) {
                    // Geometry has no glyphs to be short of; one key, forever.
                    Content.GEOMETRY -> key("geom")
                    Content.LABELS -> key("labels-complete")
                    Content.FULL -> key("complete")
                }
            }
        val provisionalKey =
            when (content) {
                Content.GEOMETRY -> null
                Content.LABELS -> diskCache?.let { key("labels-g${glyphGeneration.get()}") }
                Content.FULL -> diskCache?.let { key("g${glyphGeneration.get()}") }
            }
        for (candidate in listOfNotNull(completeKey, provisionalKey)) {
            val hit = diskCache?.get(candidate)
            if (hit != null) {
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    Log.d(
                        TAG,
                        "tile ${request.z}/${request.x}/${request.y} content=$content disk-hit " +
                            "bytes=${hit.size}",
                    )
                }
                return Ready(hit = hit)
            }
        }

        val plan = JSONArray(renderer.plan(request.z, request.x, request.y))
        val tiles = ArrayList<ByteArray?>(plan.length())

        // Fetch and rasterise are timed separately: when a tile is slow, the
        // answer is almost always one or the other, and guessing wastes time.
        val fetchStarted = System.nanoTime()
        // In parallel, because a plan is no longer one tile: the renderer also
        // asks for the ring of neighbours so a label at the edge can be drawn
        // whole, and nine round trips one after another is a second of waiting
        // for what takes a fraction of it at once. Most are cache hits in
        // steady use -- every tile is its neighbours' neighbour.
        val urls =
            (0 until plan.length()).map {
                val source = plan.getJSONObject(it)
                // Preserve positional entries for Rust's plan, but avoid both
                // downloading and packing neighbours used only by labels.
                if (content == Content.GEOMETRY && source.optBoolean("labelsOnly", false)) {
                    null
                } else {
                    source.getString("url")
                }
            }
        val fetchStats =
            Array(STAT_COUNT) {
                java.util.concurrent.atomic
                    .AtomicLong()
            }
        // What the device holds is answered here, on this thread; only what
        // has to come over the network is queued. The order matters on a bad
        // network: a package tile read behind thirty-two fetches that each
        // time out after fifteen seconds is a white map for half a minute.
        val pending = arrayOfNulls<Pending>(urls.size)
        urls.indices
            .sortedBy { index ->
                val labelsOnly = plan.getJSONObject(index).optBoolean("labelsOnly", false)
                if (labelsOnly) 1_000 + index else index
            }.forEach { index ->
                val url = urls[index] ?: return@forEach
                pending[index] = resolveSource(url, fetchStats)
            }
        val deadline = fetchStarted + dataWaitMs * 1_000_000
        val outcomes = awaitSources(pending, deadline, isCancelled)
        if (outcomes == null) {
            fetchStats[STAT_CANCELLED].addAndGet(pending.count { it?.flight != null }.toLong())
            pending.forEach { it?.flight?.leave() }
            return null
        }
        // Past the deadline: drawn now without the ones still on their way;
        // they stay held, and the tile is redrawn when they land.
        var stillComing = 0
        for (index in pending.indices) {
            val source = pending[index] ?: continue
            if (outcomes[index] != null) {
                source.flight?.leave()
                continue
            }
            stillComing++
            awaitedSources.incrementAndGet()
            source.future.whenComplete { outcome, _ ->
                source.flight?.leave()
                awaitedSources.decrementAndGet()
                if (outcome?.bytes != null) onSourcesArrived()
            }
        }
        outcomes.forEach { tiles.add(it?.bytes) }
        fetchStats[STAT_BLOCKED].addAndGet(outcomes.count { it?.unavailable == true }.toLong())
        val fetchMs = (System.nanoTime() - fetchStarted) / 1_000_000
        if (stillComing > 0) drawnShortSinceHandover.set(true)
        if (closed) return null

        // Cached ranges belong in the store before the tile is judged to be
        // missing them; otherwise the first tile of a launch is drawn bare and
        // handed over a moment later for no reason. Geometry has no glyphs, so
        // it does not wait on them.
        if (content != Content.GEOMETRY && glyphsWarmed.count > 0L) {
            runCatching {
                glyphsWarmed.await(GLYPH_WARM_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }

        // Its labels' glyphs and its icons' sheet are waited for, like its
        // sources, so the tile is answered once with its labels on it. Short
        // of either counts the same: the tile is missing ink.
        val glyphs =
            if (content == Content.GEOMETRY) {
                Ink.COMPLETE
            } else {
                loadGlyphs(request, tiles, deadline, isCancelled) ?: run {
                    if (Log.isLoggable(TAG, Log.DEBUG)) {
                        Log.d(TAG, "tile ${request.z}/${request.x}/${request.y} dropped waiting for glyphs")
                    }
                    return null
                }
            }
        return Ready(
            tiles = tiles,
            glyphs = glyphs,
            // A tile drawn while the network was off and a source was not in
            // the package is missing ink, like one drawn short of glyphs --
            // but nothing will arrive to redraw it, so it must not be kept at
            // all. Nor is one drawn before a slow source landed: it is about
            // to be redrawn whole.
            drawnShortOfSources = fetchStats[STAT_BLOCKED].get() > 0 || stillComing > 0,
            completeKey = completeKey,
            provisionalKey = provisionalKey,
            groundKey = key("geom"),
            fetchSummary =
                "sources=${urls.count { it != null }} planned=${plan.length()} fetch=${fetchMs}ms " +
                    "mvt(mem=${fetchStats[STAT_MEMORY].get()} local=${fetchStats[STAT_LOCAL].get()} " +
                    "disk=${fetchStats[STAT_DISK].get()} coming=$stillComing " +
                    "net=${fetchStats[STAT_NETWORK].get()} shared=${fetchStats[STAT_SHARED].get()} " +
                    "blocked=${fetchStats[STAT_BLOCKED].get()} cancel=${fetchStats[STAT_CANCELLED].get()} " +
                    "queue=${fetchStats[STAT_QUEUE_MS].get()}ms)",
        )
    }

    /**
     * The ground of every tile the GPU drew, straight RGBA, keyed like the
     * disk cache. A glyph generation arriving redraws the tile, and with this
     * the redraw is the labels and a PNG encode, not the geometry again.
     */
    private val groundRasters =
        object : LruCache<String, ByteArray>(64 shl 20) {
            override fun sizeOf(
                key: String,
                value: ByteArray,
            ): Int = value.size
        }

    /**
     * Labels over a ground the GPU drew earlier: the whole cost of a glyph
     * generation arriving, once the ground is in [groundRasters].
     */
    private fun compositeLabels(
        request: TileRequest,
        ground: ByteArray,
        tiles: List<ByteArray?>,
    ): ByteArray? {
        if (ground.size != groundResolution * groundResolution * 4) return null
        val rgba = ground.copyOf()
        if (!glyphsUnavailable) {
            runCatching { renderer.drawLabels(request.z, request.x, request.y, groundResolution, rgba, tiles) }
                .onFailure { Log.w(TAG, "label pass failed on the cached ground", it) }
        }
        // The encoder reads a direct buffer only.
        val buffer =
            java.nio.ByteBuffer
                .allocateDirect(rgba.size)
                .order(java.nio.ByteOrder.nativeOrder())
        buffer.put(rgba)
        buffer.rewind()
        return com.mapconductor.core.tileserver.TilePngEncoder
            .encode(buffer, groundResolution, groundResolution, premultiplied = false)
    }

    /**
     * Draws the ground: on the GPU when there is one and no pattern in the
     * tile, on the CPU otherwise. [Content.FULL] also composites labels over
     * the readback, the single-layer behaviour.
     */
    private fun renderGroundTile(
        request: TileRequest,
        tiles: List<ByteArray?>,
        isCancelled: () -> Boolean,
        content: Content,
        cacheGroundAs: String?,
    ): ByteArray? {
        // Patterns and complex polygons use the CPU; the latter avoids
        // triangulation that can take tens of seconds on a tablet.
        val onGpu =
            gpu != null &&
                runCatching { !renderer.needsCpu(request.z, tiles) }.getOrDefault(true)
        if (gpu != null && !onGpu && Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(
                TAG,
                "tile ${request.z}/${request.x}/${request.y} drawn on the CPU: " +
                    "a pattern or complex polygon requires scanline rendering",
            )
        }
        if (onGpu) {
            // GL submission is serialized by the rasterizer. Sharing the
            // label semaphore here increased viewport latency on Pixel 5a.
            val drawn =
                try {
                    renderOnGpu(request, tiles, withLabels = content == Content.FULL, isCancelled, cacheGroundAs)
                } catch (error: Throwable) {
                    // Logged, not swallowed: a silent catch here is what made a
                    // GPU path that fell back on every single tile look healthy.
                    Log.w(TAG, "GPU render failed; falling back to the CPU", error)
                    null
                }
            if (drawn != null) {
                gpuRenderCount.incrementAndGet()
                return drawn
            }
            if (closed || isCancelled()) return null
            gpuFallbackCount.incrementAndGet()
        }
        // A GPU failure must not lose the tile; the CPU can always draw it.
        if (!renderSlots.acquireUnlessCancelled { closed || isCancelled() }) return null
        return try {
            // Waiting for a slot is where a tile spends its time when the map
            // is busy, and the map can lose interest while it waits.
            if (closed || isCancelled()) return null
            runCatching {
                renderer.render(
                    request.z,
                    request.x,
                    request.y,
                    groundResolution,
                    tiles,
                    geometryOnly = content == Content.GEOMETRY,
                )
            }.getOrNull()
        } finally {
            renderSlots.release()
        }
    }

    /**
     * Draws the labels and icons on a transparent ground.
     *
     * Pure CPU: no GL thread, no readback -- which is the point of serving
     * them as their own layer. Eight of these can run at once while the GPU
     * draws geometry underneath.
     */
    private fun renderLabelTile(
        request: TileRequest,
        tiles: List<ByteArray?>,
        isCancelled: () -> Boolean,
    ): ByteArray? {
        val queued = System.nanoTime()
        if (!renderSlots.acquireUnlessCancelled { closed || isCancelled() }) return null
        val started = System.nanoTime()
        return try {
            if (isCancelled()) return null
            // Drawn at twice the tile's nominal size. The image is stretched
            // over the same ground either way, and at one-to-one every glyph
            // was being blown up by the screen's density and read as blur --
            // text is where resolution is seen, so text is where it is spent.
            // The ground layer stays at one-to-one: a fill's edge does not
            // show it the way a letter does, and its cost is per pixel on the
            // GPU readback.
            val resolution = tileSize * maxOf(renderScale, LABEL_RESOLUTION)
            val rendered =
                runCatching {
                    renderer.renderLabels(request.z, request.x, request.y, resolution, tiles)
                }.getOrElse {
                    Log.w(TAG, "label tile failed", it)
                    return null
                }
            val placed = rendered?.placed ?: 0
            // A tile with nothing on it is common -- water, fields -- and one
            // shared transparent PNG serves them all.
            val drawn = System.nanoTime()
            val png =
                if (rendered == null) {
                    emptyLabelTile
                } else {
                    try {
                        encodeLabelTile(rendered.buffer, resolution)
                    } finally {
                        rendered.close()
                    }
                }
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                Log.d(
                    TAG,
                    "labels ${request.z}/${request.x}/${request.y} placed=$placed " +
                        "queue=${(started - queued) / 1_000_000.0}ms " +
                        "draw=${(drawn - started) / 1_000_000.0}ms " +
                        "encode=${(System.nanoTime() - drawn) / 1_000_000.0}ms",
                )
            }
            png
        } finally {
            renderSlots.release()
        }
    }

    /** One fully transparent tile, encoded once. */
    private val emptyLabelTile: ByteArray by lazy {
        val resolution = tileSize * maxOf(renderScale, LABEL_RESOLUTION)
        encodeLabelTile(ByteArray(resolution * resolution * 4), resolution)
            ?: ByteArray(0)
    }

    /**
     * Direct buffers for the label encoder.
     *
     * Capped below the worker count on purpose: at label resolution each is
     * several megabytes, and [renderSlots] already bounds how many renders
     * run at once.
     */
    private val labelEncodeBuffers =
        java.util.concurrent.ArrayBlockingQueue<java.nio.ByteBuffer>(4)

    private fun encodeLabelTile(
        rgba: ByteArray,
        resolution: Int,
    ): ByteArray? {
        val buffer =
            labelEncodeBuffers.poll()?.takeIf { it.capacity() >= rgba.size }
                ?: java.nio.ByteBuffer.allocateDirect(rgba.size)
        return try {
            buffer.clear()
            buffer.put(rgba)
            buffer.rewind()
            // Premultiplied, not straight. The label pass composites source-
            // over into a transparent buffer, and that arithmetic leaves each
            // channel scaled by its own alpha. Encoding it as straight alpha
            // is what turned the style's white halo into a grey shadow: white
            // at 0.8 was stored as the grey 204 and composited again by the
            // map. On the old opaque single layer alpha was always one, so
            // the two readings agreed and the bug had nowhere to show.
            com.mapconductor.core.tileserver.TilePngEncoder
                .encode(buffer, resolution, resolution, premultiplied = true)
        } finally {
            labelEncodeBuffers.offer(buffer)
        }
    }

    /** Encodes Rust-owned label pixels without another 4 MiB staging copy. */
    private fun encodeLabelTile(
        rgba: java.nio.ByteBuffer,
        resolution: Int,
    ): ByteArray? =
        com.mapconductor.core.tileserver.TilePngEncoder
            .encode(rgba, resolution, resolution, premultiplied = true)

    /** How far a tile's glyphs and icons got. */
    private enum class Ink {
        /** Everything its labels and icons need is in. */
        COMPLETE,

        /** Something is missing that is not coming: a range the server lacks. */
        SHORT,

        /** Something is missing and still on its way; the tile is handed over when it lands. */
        AWAITED,
    }

    /**
     * Loads the glyph ranges this tile's labels need, and the sprite sheet
     * when the style draws icons, waiting for them until [deadlineNanos].
     *
     * Not waiting was tried, and drawn early it was: the tile went out with
     * whatever glyphs were in, and the ones that arrived later brought the
     * labels through a handover that refetched every tile on screen -- after
     * every zoom the map showed its tiles and then loaded them all again. A
     * range is a 0.4 to 1.3 second round trip, so waiting for the few a tile
     * wants costs about one of them; the ranges are shared between tiles, so
     * a viewport waits for its ranges once, not once per tile.
     *
     * Returns how complete the tile's ink is, or null when it was cancelled
     * while waiting.
     */
    private fun loadGlyphs(
        request: TileRequest,
        tiles: List<ByteArray?>,
        deadlineNanos: Long,
        isCancelled: () -> Boolean,
    ): Ink? {
        val waits = ArrayList<java.util.concurrent.CompletableFuture<Unit>>()
        if (renderer.needsSprite()) waits.add(spriteSettled)
        var needed =
            if (glyphsUnavailable || closed) {
                emptyList()
            } else {
                runCatching { renderer.neededGlyphs(request.z, request.x, request.y, tiles) }
                    .getOrElse { emptyList() }
            }

        // Ranges the device holds go in now, on this thread. Through the
        // fetch threads they would wait behind ranges on their way over a
        // network that may not be answering.
        val local = localTile
        if (local != null && needed.isNotEmpty()) {
            var added = 0
            for (url in needed) {
                if (!requestedGlyphs.add(url)) continue
                val bytes = runCatching { local(url) }.getOrNull()
                val count =
                    if (bytes == null || bytes.isEmpty()) {
                        0
                    } else {
                        runCatching { renderer.addGlyphsForUrl(url, bytes) }.getOrDefault(0)
                    }
                if (count > 0) added += count else requestedGlyphs.remove(url)
            }
            if (added > 0) {
                needed =
                    runCatching { renderer.neededGlyphs(request.z, request.x, request.y, tiles) }
                        .getOrElse { emptyList() }
            }
        }

        for (url in needed) {
            // Joined when someone is already fetching it. A range claimed
            // with no fetch under way was asked for and not there; asking
            // again would get the same answer.
            val flying = glyphFlights[url]
            if (flying != null) {
                waits.add(flying)
                continue
            }
            if (url in requestedGlyphs) continue
            val mine = java.util.concurrent.CompletableFuture<Unit>()
            val existing = glyphFlights.putIfAbsent(url, mine)
            if (existing != null) {
                waits.add(existing)
                continue
            }
            requestedGlyphs.add(url)
            waits.add(mine)
            fetchGlyphRange(url, mine)
        }
        if (waits.isEmpty()) return Ink.COMPLETE

        for (future in waits) {
            while (!future.isDone) {
                if (closed || isCancelled()) return null
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0) break
                try {
                    future.get(minOf(remaining, AWAIT_SLICE_NANOS), java.util.concurrent.TimeUnit.NANOSECONDS)
                } catch (_: java.util.concurrent.TimeoutException) {
                } catch (_: Exception) {
                    break
                }
            }
        }

        val stillComing = waits.any { !it.isDone }
        val stillNeeded =
            !glyphsUnavailable &&
                runCatching { renderer.neededGlyphs(request.z, request.x, request.y, tiles) }
                    .getOrElse { emptyList() }
                    .isNotEmpty()
        val iconsMissing = renderer.needsSprite()
        return when {
            stillComing -> Ink.AWAITED
            stillNeeded || iconsMissing -> Ink.SHORT
            else -> Ink.COMPLETE
        }
    }

    /** Fetches one glyph range on [glyphFetchers]; [done] completes however it ends. */
    private fun fetchGlyphRange(
        url: String,
        done: java.util.concurrent.CompletableFuture<Unit>,
    ) {
        glyphsInFlight.incrementAndGet()
        val finish = {
            glyphFlights.remove(url, done)
            glyphsInFlight.decrementAndGet()
            done.complete(Unit)
        }
        val queued =
            runCatching {
                glyphFetchers.execute {
                    try {
                        if (closed) return@execute
                        val cached = glyphCache?.get(url)
                        val fetched = if (cached != null) Result.success(cached) else runCatching { fetchTile(url) }
                        if (fetched.exceptionOrNull() is OfflineUnavailableException) {
                            // Unclaimed: the range is there to be had
                            // once the network is back.
                            requestedGlyphs.remove(url)
                            return@execute
                        }
                        val bytes =
                            fetched.getOrNull()?.also {
                                // Ranges do not change, so this is kept
                                // without an expiry.
                                if (cached == null) glyphCache?.put(url, it)
                            }
                        if (bytes == null || bytes.isEmpty()) {
                            // Left in the claimed set: a range the server
                            // does not have will not appear on a retry.
                            Log.w(TAG, "glyph range unavailable: $url")
                            return@execute
                        }
                        val added =
                            runCatching { renderer.addGlyphsForUrl(url, bytes) }.getOrElse {
                                Log.w(TAG, "glyph range would not parse: $url", it)
                                0
                            }
                        if (added > 0) onGlyphsArrived()
                    } finally {
                        finish()
                    }
                }
            }
        if (queued.isFailure) {
            requestedGlyphs.remove(url)
            finish()
        }
    }

    /**
     * Tells the layer that tiles drawn before now are missing labels.
     *
     * Coalesced: a viewport's worth of ranges lands in a burst, and asking the
     * map to refetch on each one would redraw everything dozens of times for
     * the same result. The generation is what makes the already-rendered tiles
     * stale — without it the caches would keep serving the unlabelled ones.
     */
    private fun onGlyphsArrived() {
        glyphGeneration.incrementAndGet()
        if (!glyphNotifyPending.compareAndSet(false, true)) return
        // Its own thread: the fetch pool is six wide and a sleeper sitting in
        // it is one fewer range in flight.
        val waiter =
            Thread {
                val deadline = System.nanoTime() + glyphNotifyMaxWaitMs * 1_000_000L
                try {
                    Thread.sleep(glyphNotifyQuietMs)
                    // Hold the window open while ranges are still coming.
                    while (glyphsInFlight.get() > 0 && System.nanoTime() < deadline && !closed) {
                        Thread.sleep(glyphNotifyQuietMs)
                    }
                } catch (_: InterruptedException) {
                    glyphNotifyPending.set(false)
                    return@Thread
                }
                glyphNotifyPending.set(false)
                if (closed) return@Thread
                // Nothing to hand over to: every tile drawn since the last one
                // had all the glyphs it wanted, so the picture on screen is
                // already the finished picture. A handover here would refetch
                // and redraw the viewport to arrive at the same pixels.
                if (!provisionalSinceHandover.compareAndSet(true, false)) {
                    if (Log.isLoggable(TAG, Log.DEBUG)) {
                        Log.d(TAG, "glyphs arrived but no tile was waiting on them")
                    }
                    return@Thread
                }
                // The vector tiles are deliberately not dropped. Glyphs change
                // what a tile is drawn *with*, not what it contains, and
                // throwing them away made every handover refetch the viewport
                // over the network before it could redraw it.
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    Log.d(TAG, "glyph generation -> ${glyphGeneration.get()}; tiles hand over")
                }
                runCatching { onGlyphsLoaded?.invoke() }
                    .onFailure { Log.w(TAG, "glyph notification failed", it) }
            }
        waiter.isDaemon = true
        waiter.name = "mc-glyph-notify"
        waiter.start()
    }

    private fun renderOnGpu(
        request: TileRequest,
        tiles: List<ByteArray?>,
        withLabels: Boolean,
        isCancelled: () -> Boolean,
        cacheGroundAs: String? = null,
    ): ByteArray? {
        val rasterizer = gpu ?: return null
        val queued = System.nanoTime()
        if (closed || isCancelled()) return null
        if (!gpuPrepareSlots.acquireUnlessCancelled { closed || isCancelled() }) return null
        val started = System.nanoTime()
        val tessellated =
            try {
                if (closed || isCancelled()) return null
                val lengths = IntArray(tiles.size) { tiles[it]?.size ?: 0 }
                val data = ByteArray(lengths.sum())
                var offset = 0
                for (tile in tiles) {
                    if (tile == null) continue
                    tile.copyInto(data, offset)
                    offset += tile.size
                }
                TessellatedTile(
                    renderer.tessellate(
                        request.z, request.x, request.y, groundResolution, data, lengths,
                    ),
                )
            } finally {
                gpuPrepareSlots.release()
            }
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(
                TAG,
                "prepare ${request.z}/${request.x}/${request.y} " +
                    "queue=${(started - queued) / 1_000_000.0}ms " +
                    "cpu=${(System.nanoTime() - started) / 1_000_000.0}ms",
            )
        }
        if (closed || isCancelled()) {
            tessellated.close()
            return null
        }
        // The tessellator produces fills and lines; labels come from a
        // distance field per glyph and are drawn over the readback. Without
        // this the GPU path lost every label a style asked for and said
        // nothing about it.
        val drawLabels = withLabels && !glyphsUnavailable
        val decorate: ((ByteArray) -> Unit)? =
            if (!drawLabels && cacheGroundAs == null) {
                null
            } else {
                { rgba ->
                    if (cacheGroundAs != null) groundRasters.put(cacheGroundAs, rgba.copyOf())
                    if (drawLabels) {
                        runCatching {
                            renderer.drawLabels(request.z, request.x, request.y, groundResolution, rgba, tiles)
                        }.onFailure { Log.w(TAG, "label pass failed on the GPU readback", it) }
                    }
                }
            }
        return rasterizer.renderPng(tessellated, decorate) { closed || isCancelled() }
    }

    /**
     * One source's bytes, for code that wants them now (and for the tests
     * that check two readers share one read).
     */
    private fun sourceTile(
        url: String,
        stats: Array<java.util.concurrent.atomic.AtomicLong>,
    ): ByteArray? {
        val source = resolveSource(url, stats)
        return try {
            runCatching { source.future.get() }.getOrNull()?.bytes
        } finally {
            source.flight?.leave()
        }
    }

    /**
     * Finds a source, or sets about fetching it.
     *
     * Memory, the device ([localTile]), then the disk cache, all on the
     * calling thread and all before anything is queued: these take
     * milliseconds, and putting them in the fetch pool put them behind
     * fetches that, on a bad network, take fifteen seconds each. Only a
     * source none of them has goes to [sourceFetchers].
     *
     * A source someone is already fetching is joined, not fetched again; the
     * returned [Pending.flight] is then held, and has to be let go.
     */
    private fun resolveSource(
        url: String,
        stats: Array<java.util.concurrent.atomic.AtomicLong>,
    ): Pending {
        cache.get(url)?.let {
            stats[STAT_MEMORY].incrementAndGet()
            return Pending(
                java.util.concurrent.CompletableFuture
                    .completedFuture(SourceOutcome(it)),
                null,
            )
        }
        if (empties.contains(url)) {
            return Pending(
                java.util.concurrent.CompletableFuture
                    .completedFuture(SourceOutcome(null)),
                null,
            )
        }
        while (true) {
            val existing = inFlight[url]
            if (existing != null) {
                if (existing.join()) {
                    stats[STAT_SHARED].incrementAndGet()
                    return Pending(existing.result, existing)
                }
                // Given up on by everyone just now; start again.
                inFlight.remove(url, existing)
                continue
            }
            val mine = Flight()
            mine.join()
            if (inFlight.putIfAbsent(url, mine) != null) continue
            val local =
                try {
                    localSource(url, stats)
                } catch (error: Throwable) {
                    inFlight.remove(url, mine)
                    mine.result.complete(SourceOutcome(null, unavailable = true))
                    throw error
                }
            if (local != null) {
                // Shared reads: a cold memory cache lets neighbouring tiles
                // ask for the same file at once, and they all get this one.
                inFlight.remove(url, mine)
                mine.result.complete(local)
                mine.leave()
                return Pending(mine.result, null)
            }
            val queued = System.nanoTime()
            try {
                sourceFetchers.execute {
                    stats[STAT_QUEUE_MS].addAndGet((System.nanoTime() - queued) / 1_000_000)
                    fetchSource(url, mine, stats)
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                inFlight.remove(url, mine)
                mine.result.complete(SourceOutcome(null, unavailable = true))
            }
            return Pending(mine.result, mine)
        }
    }

    /** What the device can say about [url] without the network, or null. */
    private fun localSource(
        url: String,
        stats: Array<java.util.concurrent.atomic.AtomicLong>,
    ): SourceOutcome? {
        // A prior flight may have filled memory between the first lookup and
        // claiming this URL.
        cache.get(url)?.let {
            stats[STAT_MEMORY].incrementAndGet()
            return SourceOutcome(it)
        }
        if (empties.contains(url)) return SourceOutcome(null)
        // An archive on the device answers in place, like a package. Its
        // tiles are not kept on disk: they are on disk already.
        if (pmtiles.isLocal(url)) {
            val bytes =
                try {
                    pmtiles.tile(url)
                } catch (error: java.io.IOException) {
                    Log.w(TAG, "archive tile could not be read: $url", error)
                    return SourceOutcome(null, unavailable = true)
                }
            if (bytes == null) {
                empties.add(url)
                return SourceOutcome(null)
            }
            stats[STAT_LOCAL].incrementAndGet()
            cache.put(url, bytes)
            return SourceOutcome(bytes)
        }
        // The package before the cache: it is what was asked for, and it is
        // never asked about again. Kept in memory only -- it is on disk
        // already.
        localTile?.invoke(url)?.takeIf { it.isNotEmpty() }?.let {
            stats[STAT_LOCAL].incrementAndGet()
            cache.put(url, it)
            return SourceOutcome(it)
        }
        val kept = sourceDiskCache?.get(url) ?: return null
        stats[STAT_DISK].incrementAndGet()
        cache.put(url, kept.bytes)
        // Drawn now, asked about in the background.
        revalidator?.revalidate(url, kept)
        return SourceOutcome(kept.bytes)
    }

    /** The network half of [resolveSource], on a fetch thread. */
    private fun fetchSource(
        url: String,
        flight: Flight,
        stats: Array<java.util.concurrent.atomic.AtomicLong>,
    ) {
        // Nobody wants it any more: the map moved on before a thread got here.
        if (closed || flight.abandonIfUnwanted()) {
            inFlight.remove(url, flight)
            flight.result.complete(SourceOutcome(null, unavailable = true))
            return
        }
        val outcome =
            try {
                fetchAndRemember(url, stats)
            } catch (error: Throwable) {
                SourceOutcome(null, unavailable = true)
            }
        inFlight.remove(url, flight)
        flight.result.complete(outcome)
    }

    private fun fetchAndRemember(
        url: String,
        stats: Array<java.util.concurrent.atomic.AtomicLong>,
    ): SourceOutcome {
        // A source that answers "no tile here" is remembered, because it will
        // answer the same way tomorrow. A source that fails to answer is not:
        // treating a dropped connection as an empty tile leaves a hole in the
        // map for as long as the app runs, and the hole is invisible from
        // here -- the tile simply draws without that data.
        stats[STAT_NETWORK].incrementAndGet()
        val fetched =
            runCatching {
                // The built-in fetch keeps what the server said about the
                // tile, so it can be asked about rather than downloaded again.
                when {
                    // A remote archive or GeoPackage: ranges of one file,
                    // which no HTTP cache below could revalidate by this URL.
                    pmtiles.owns(url) -> {
                        // Through an offline package's fetcher when there is
                        // one, so its online switch holds here too.
                        val packaged = fetchTile as? OfflinePackage.Fetcher
                        val bytes = if (packaged != null) packaged.fetch(url, pmtiles::tile) else pmtiles.tile(url)
                        SourceResponse(bytes)
                    }
                    else -> missFetch?.fetch(url, null, null) ?: SourceResponse(fetchTile(url))
                }
            }
        val response = fetched.getOrNull()
        val bytes = response?.bytes
        if (bytes == null) {
            val error = fetched.exceptionOrNull()
            if (error == null) {
                empties.add(url)
                return SourceOutcome(null)
            }
            // Not an answer: the network is off (offline with a package), or
            // failed. The tile is drawn without this source and not kept, so
            // it is drawn again once the network is back.
            if (error !is OfflineUnavailableException) {
                Log.w(TAG, "source tile failed; will try again: $url", error)
            }
            return SourceOutcome(null, unavailable = true)
        }
        cache.put(url, bytes)
        if (!pmtiles.owns(url)) {
            sourceDiskCache?.put(url, bytes, response.etag, response.lastModified, response.maxAgeSeconds)
        }
        return SourceOutcome(bytes)
    }

    /**
     * Waits for a tile's sources until [deadlineNanos], and no longer.
     *
     * Returns each source's outcome, null for one still on its way; or null
     * altogether when the tile was cancelled. Polls in slices so a tile the
     * map gave up on stops waiting promptly.
     */
    private fun awaitSources(
        pending: Array<Pending?>,
        deadlineNanos: Long,
        isCancelled: () -> Boolean,
    ): Array<SourceOutcome?>? {
        val outcomes = arrayOfNulls<SourceOutcome>(pending.size)
        for (index in pending.indices) {
            val future = pending[index]?.future ?: continue
            while (true) {
                if (closed || isCancelled()) return null
                if (future.isDone) {
                    outcomes[index] = runCatching { future.get() }.getOrElse { SourceOutcome(null, unavailable = true) }
                    break
                }
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0) break
                try {
                    outcomes[index] =
                        future.get(
                            minOf(remaining, AWAIT_SLICE_NANOS),
                            java.util.concurrent.TimeUnit.NANOSECONDS,
                        )
                    break
                } catch (_: java.util.concurrent.TimeoutException) {
                } catch (_: Exception) {
                    outcomes[index] = SourceOutcome(null, unavailable = true)
                    break
                }
            }
        }
        return outcomes
    }

    /**
     * Tells the layer that tiles drawn before now were missing sources that
     * have since arrived, or were drawn from sources that have changed.
     *
     * Coalesced like [onGlyphsArrived], for the same reason: sources land in
     * bursts, and a refetch per arrival would redraw the screen over and over
     * to reach one picture. The window is held while sources drawn-short tiles
     * are waiting on, or revalidations, are still in flight, up to a cap, so
     * a bad network does not turn into a redraw every few hundred
     * milliseconds. Revalidations come in bursts too: a cache left for weeks
     * is asked about tile by tile when the map opens, and upstream data that
     * changed meanwhile would otherwise hand the layer over once per answer.
     */
    private fun onSourcesArrived() {
        if (!sourcesNotifyPending.compareAndSet(false, true)) return
        val waiter =
            Thread {
                val deadline = System.nanoTime() + glyphNotifyMaxWaitMs * 1_000_000L
                try {
                    Thread.sleep(glyphNotifyQuietMs)
                    while (sourcesStillComing() && System.nanoTime() < deadline && !closed) {
                        Thread.sleep(glyphNotifyQuietMs)
                    }
                } catch (_: InterruptedException) {
                    sourcesNotifyPending.set(false)
                    return@Thread
                }
                sourcesNotifyPending.set(false)
                if (closed) return@Thread
                val short = drawnShortSinceHandover.getAndSet(false)
                val changed = sourcesChangedSinceHandover.getAndSet(false)
                if (!short && !changed) return@Thread
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    Log.d(TAG, "sources arrived (short=$short changed=$changed); tiles hand over")
                }
                runCatching { onSourcesLoaded?.invoke() }
                    .onFailure { Log.w(TAG, "source notification failed", it) }
            }
        waiter.isDaemon = true
        waiter.name = "mc-source-notify"
        waiter.start()
    }

    private fun sourcesStillComing(): Boolean = awaitedSources.get() > 0 || (revalidator?.inFlight ?: 0) > 0

    private val closeStarted =
        java.util.concurrent.atomic
            .AtomicBoolean()

    private fun beginClose(): Boolean {
        if (!closeStarted.compareAndSet(false, true)) return false
        closed = true
        onGlyphsLoaded = null
        onSourcesLoaded = null
        revalidator?.close()
        glyphFetchers.shutdownNow().forEach { (it as? java.util.concurrent.Future<*>)?.cancel(false) }
        sourceFetchers.shutdownNow().forEach { (it as? java.util.concurrent.Future<*>)?.cancel(false) }
        return true
    }

    private fun releaseResources() {
        try {
            gpu?.close()
        } finally {
            try {
                // Retain the renderer's write lock: an in-flight JNI call
                // must finish before its native allocation can be freed.
                renderer.close()
            } finally {
                cache.evictAll()
                groundRasters.evictAll()
                empties.clear()
                pmtiles.close()
            }
        }
    }

    /**
     * The feature a click hits among the style's GeoPackage sources, read from
     * the files this provider opened for its tiles; see [GeoPackageSources.featureAt].
     */
    internal fun featureAt(
        styleJson: String,
        longitude: Double,
        latitude: Double,
        zoom: Double,
    ): VectorTileFeature? = pmtiles.featureAt(styleJson, longitude, latitude, zoom)

    /** Stops accepting tiles immediately and waits for native/GL cleanup off the UI thread. */
    fun closeAsync() {
        if (!beginClose()) return
        Thread({
            try {
                releaseResources()
            } catch (error: Exception) {
                Log.e(TAG, "asynchronous renderer cleanup failed", error)
            }
        }, "vectortile-close").apply { isDaemon = true }.start()
    }

    /** Releases resources synchronously. Use [closeAsync] when disposing a UI layer. */
    override fun close() {
        if (!beginClose()) return
        releaseResources()
    }
}
