package com.mapconductor.vectortile

/**
 * A feature of a vector tile layer that a click hit: the source layer (for a
 * GeoPackage, the feature table) it is in, its id and its attributes.
 *
 * js-vectortile's and ios-vectortile's `VectorTileFeature` are the same.
 */
data class VectorTileFeature(
    val sourceLayer: String,
    /** The feature's id: for a GeoPackage, the row's id as a [Long]; null when it has none. */
    val id: Any?,
    /** The attributes, as `GeoPackageFeature.properties` gives them. */
    val properties: Map<String, Any?>,
)

/** How near, in screen pixels, a click has to be to a line or a point to hit it. */
const val VECTOR_TILE_CLICK_TOLERANCE_PX: Double = 8.0
