package com.mapconductor.vectortile

import java.io.Closeable

/**
 * The sources a style names by a scheme only MapConductor reads --
 * `pmtiles://` ([PMTilesSources]) and `geopackage://` ([GeoPackageSources])
 * -- seen as one: each rewrites the style to name tiles it answers itself.
 */
internal class StyleArchives(
    headers: Map<String, String>,
) : Closeable {
    private val pmtiles = PMTilesSources(headers)
    private val geoPackages = GeoPackageSources(headers)

    /** See [PMTilesSources.rewrite]. */
    fun rewrite(styleJson: String): String = geoPackages.rewrite(pmtiles.rewrite(styleJson))

    /** See [PMTilesSources.rewriteServedBy]. */
    fun rewriteServedBy(
        styleJson: String,
        filesUrl: String,
    ): String = geoPackages.rewriteServedBy(pmtiles.rewriteServedBy(styleJson, filesUrl), filesUrl)

    /** See [PMTilesSources.annotate]. */
    fun annotate(styleJson: String): String = geoPackages.annotate(pmtiles.annotate(styleJson))

    /** Whether [url] is one of the tiles [rewrite] made. */
    fun owns(url: String): Boolean = pmtiles.owns(url) || geoPackages.owns(url)

    /**
     * Whether [url] is read from the device, quickly enough to answer in
     * place. Never a GeoPackage tile: cutting one reads and clips every
     * feature in it, which is work for a fetch thread even from a local file.
     */
    fun isLocal(url: String): Boolean = pmtiles.isLocal(url)

    /**
     * The tile [url] names; null when there is none.
     *
     * @throws java.io.IOException when it cannot be read now
     */
    fun tile(url: String): ByteArray? = if (geoPackages.owns(url)) geoPackages.tile(url) else pmtiles.tile(url)

    /** Answers a request under the files route [rewriteServedBy] named; null for anything else. */
    fun servedFile(relativePath: String): ByteArray? =
        geoPackages.servedFile(relativePath) ?: pmtiles.servedFile(relativePath)

    /** See [GeoPackageSources.featureAt]. */
    fun featureAt(
        styleJson: String,
        longitude: Double,
        latitude: Double,
        zoom: Double,
        tolerancePx: Double = VECTOR_TILE_CLICK_TOLERANCE_PX,
    ): VectorTileFeature? = geoPackages.featureAt(styleJson, longitude, latitude, zoom, tolerancePx)

    /** What a style drew that cannot be shown, since last asked. */
    fun takeReports(): List<String> = geoPackages.takeReports()

    override fun close() {
        try {
            pmtiles.close()
        } finally {
            geoPackages.close()
        }
    }

    companion object {
        /** Whether [styleJson] may name a source read here; cheap, and may say yes wrongly. */
        fun mayName(styleJson: String): Boolean =
            PMTilesSources.mayName(styleJson) || GeoPackageSources.mayName(styleJson)

        /** Whether a source's `url` names something read here rather than TileJSON. */
        fun isArchiveUrl(url: String): Boolean =
            url.startsWith(PMTilesSources.SCHEME) || url.startsWith(GeoPackageSources.SCHEME)
    }
}
