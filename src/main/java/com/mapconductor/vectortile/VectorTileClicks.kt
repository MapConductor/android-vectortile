package com.mapconductor.vectortile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.mapconductor.core.InternalMapConductorApi
import com.mapconductor.core.controller.OnCameraChangeReceiverInterface
import com.mapconductor.core.controller.OverlayControllerInterface
import com.mapconductor.core.features.GeoPoint
import com.mapconductor.core.features.GeoPointInterface
import com.mapconductor.core.map.LocalMapViewController
import com.mapconductor.core.map.MapCameraPosition
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A layer's `onClick`: listens to the map's clicks (those no overlay took,
 * after the app's own `onMapClick`), looks up what [styleJson]'s GeoPackage
 * sources have at the point off the main thread, and calls [onClick] on the
 * main thread when something was hit. Clicks are not consumed.
 *
 * Nothing listens unless [onClick] is set and the style may name a GeoPackage.
 *
 * @param lookup the feature at (longitude, latitude, zoom), from the files the
 *   layer already opened; null while there are none yet
 */
@Composable
@InternalMapConductorApi
internal fun VectorTileClicks(
    styleJson: String,
    lookup: ((longitude: Double, latitude: Double, zoom: Double) -> VectorTileFeature?)?,
    onClick: ((VectorTileFeature, GeoPoint) -> Unit)?,
) {
    if (onClick == null || lookup == null || !GeoPackageSources.mayName(styleJson)) return
    val controller = LocalMapViewController.current
    val currentOnClick by rememberUpdatedState(onClick)
    val currentLookup by rememberUpdatedState(lookup)
    val scope = rememberCoroutineScope()
    val camera = remember(controller) { CameraZoom() }
    DisposableEffect(controller, camera) {
        // The zoom a click is measured at. The map pushes its camera to
        // registered controllers (and re-sends the last one to a late one);
        // there is no getter to pull it from.
        controller.registerOverlayController(camera)
        val stop =
            controller.addMapClickObserver { point ->
                val zoom = camera.zoom ?: return@addMapClickObserver
                val find = currentLookup
                scope.launch {
                    val feature =
                        withContext(Dispatchers.IO) {
                            try {
                                find(point.longitude, point.latitude, zoom)
                            } catch (e: Exception) {
                                Log.w(TAG, "the feature at a click could not be read: ${e.message}")
                                null
                            }
                        } ?: return@launch
                    currentOnClick(feature, point)
                }
            }
        onDispose { stop() }
    }
}

/** Keeps the camera's zoom; draws nothing and is hit by nothing. */
@InternalMapConductorApi
private class CameraZoom :
    OverlayControllerInterface<Unit, Unit>,
    OnCameraChangeReceiverInterface {
    @Volatile
    var zoom: Double? = null

    override val zIndex: Int = 0

    override suspend fun add(data: List<Unit>) = Unit

    override suspend fun update(state: Unit) = Unit

    override suspend fun clear() = Unit

    override fun find(position: GeoPointInterface): Unit? = null

    override suspend fun onCameraChanged(mapCameraPosition: MapCameraPosition) {
        zoom = mapCameraPosition.zoom
    }

    override fun destroy() = Unit
}

private const val TAG = "VectorTileLayer"
