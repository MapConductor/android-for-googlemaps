package com.mapconductor.googlemaps.raster

import com.google.android.gms.maps.model.Tile
import com.google.android.gms.maps.model.TileOverlay
import com.google.android.gms.maps.model.TileOverlayOptions
import com.google.android.gms.maps.model.TileProvider
import com.google.android.gms.maps.model.TileProvider.NO_TILE
import com.mapconductor.core.circle.CIRCLE_TILE_LAYER_ID
import com.mapconductor.core.controller.OverlayKind
import com.mapconductor.core.controller.OverlayStacking
import com.mapconductor.core.polygon.POLYGON_TILE_LAYER_ID
import com.mapconductor.core.polyline.POLYLINE_TILE_LAYER_ID
import com.mapconductor.core.raster.RasterLayerEntityInterface
import com.mapconductor.core.raster.RasterLayerOverlayRendererInterface
import com.mapconductor.core.raster.RasterLayerSource
import com.mapconductor.core.raster.RasterLayerState
import com.mapconductor.core.raster.TileScheme
import com.mapconductor.core.tileserver.TileServerRegistry
import com.mapconductor.googlemaps.GoogleMapViewHolder
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GoogleMapRasterLayerOverlayRenderer(
    private val holder: GoogleMapViewHolder,
    private val okHttpClient: OkHttpClient,
    override val coroutine: CoroutineScope = CoroutineScope(Dispatchers.Main),
) : RasterLayerOverlayRendererInterface<TileOverlay> {
    private val localRequests = mutableMapOf<TileOverlay, GoogleLocalTileRequestQueue>()

    /** 各オーバーレイがタイルを最後に返した時刻。差し替えた古い方を外す時機に使う。 */
    private val tileActivity = mutableMapOf<TileOverlay, AtomicLong>()

    /** 差し替え済みで、新しい方のタイルが揃うのを待って外す古いオーバーレイ。 */
    private val retiring = mutableSetOf<TileOverlay>()

    /**
     * 各オーバーレイに渡したタイルプロバイダ。SDK はオーバーレイを外しても、地図を
     * 破棄しても、渡されたプロバイダをプロセス共有の表に残す（実測）。そこから
     * このレンダラ・ホルダー・MapView まで辿れてしまうので、外すときに中身を切り離す。
     */
    private val providers = mutableMapOf<TileOverlay, DetachableTileProvider>()

    internal fun updateLocalZoom(zoom: Double) {
        localRequests.values.forEach { it.updateZoom(zoom) }
    }

    internal fun refreshLocalTilesAfterZoom() {
        // Google backs off retryable null tiles. Reset that backoff after a
        // zoom settles, so returning to a cancelled zoom does not wait seconds.
        localRequests.forEach { (overlay, requests) ->
            if (requests.consumeRetryAfterZoom()) overlay.clearTileCache()
        }
    }

    internal fun cancelLocalRequests() {
        localRequests.values.forEach { it.close() }
        localRequests.clear()
    }

    /**
     * Takes every overlay this renderer added off the map. Called when the map
     * goes away: the SDK keeps a tile overlay's provider in a process-wide
     * table until the overlay is removed, and the provider reaches this
     * renderer and through it the map view. Must run on the main thread, before
     * the MapView is destroyed.
     */
    internal fun removeAllLayers() {
        cancelLocalRequests()
        (tileActivity.keys + retiring).forEach { overlay -> runCatching { overlay.remove() } }
        tileActivity.clear()
        retiring.clear()
        providers.values.forEach { it.detach() }
        providers.clear()
    }

    private fun forget(overlay: TileOverlay) {
        tileActivity.remove(overlay)
        providers.remove(overlay)?.detach()
    }

    private fun isMarkerTileRaster(state: RasterLayerState): Boolean = state.id.startsWith(MARKER_TILE_RASTER_ID_PREFIX)

    // Google は TileOverlay・GroundOverlay・Polygon・Circle・Polyline を 1 本の zIndex で重ねる
    // （Marker は常にその上）。帯の順（OverlayStacking）に沿って値を割り当てる。
    private fun resolveOverlayZIndex(state: RasterLayerState): Float =
        if (isMarkerTileRaster(state)) {
            // マーカーのタイルはマーカーの帯（ポリラインより上）。
            OverlayStacking.flatZIndex(OverlayKind.Marker, Int.MIN_VALUE)
        } else if (state.id == POLYGON_TILE_LAYER_ID) {
            // ポリゴンのタイルはポリゴンの帯の一番下（GroundImage より上、ネイティブのポリゴンより下）。
            OverlayStacking.flatZIndex(OverlayKind.Polygon, Int.MIN_VALUE)
        } else if (state.id == CIRCLE_TILE_LAYER_ID) {
            OverlayStacking.flatZIndex(OverlayKind.Circle, Int.MIN_VALUE)
        } else if (state.id == POLYLINE_TILE_LAYER_ID) {
            // ポリラインのタイルはポリラインの帯の一番下（サークルより上、ネイティブのポリラインより下）。
            OverlayStacking.flatZIndex(OverlayKind.Polyline, Int.MIN_VALUE)
        } else {
            OverlayStacking.flatZIndex(OverlayKind.RasterLayer, state.zIndex)
        }

    override suspend fun onAdd(data: List<RasterLayerOverlayRendererInterface.AddParamsInterface>): List<TileOverlay?> =
        withContext(coroutine.coroutineContext) {
            data.map { params ->
                addLayer(params.state)
            }
        }

    override suspend fun onChange(
        data: List<RasterLayerOverlayRendererInterface.ChangeParamsInterface<TileOverlay>>,
    ): List<TileOverlay?> =
        withContext(coroutine.coroutineContext) {
            data.map { params ->
                val prev = params.prev
                val next = params.current.state
                if (prev.state.source != next.source || prev.state.debug != next.debug) {
                    // 先に外すと、新しいタイルが届くまでの間（マーカータイルで 0.3 秒ほど）
                    // レイヤーが丸ごと消えて点滅する。新しい方を足してから古い方を外す。
                    localRequests.remove(prev.layer)?.close()
                    val added = addLayer(next)
                    retireWhenReplaced(prev.layer, added)
                    added
                } else {
                    updateLayer(prev.layer, next)
                    prev.layer
                }
            }
        }

    override suspend fun onRemove(data: List<RasterLayerEntityInterface<TileOverlay>>) {
        withContext(coroutine.coroutineContext) {
            data.forEach { entity ->
                localRequests.remove(entity.layer)?.close()
                forget(entity.layer)
                entity.layer.remove()
            }
            retiring.forEach {
                forget(it)
                it.remove()
            }
            retiring.clear()
        }
    }

    /**
     * [old] を、[replacement] がタイルを返し終えたころに外す。
     *
     * Google Maps にはタイルを描き終えた通知が無いので、新しい方がタイルを 1 枚以上返し、
     * そのあと [RETIRE_QUIET_MS] のあいだ頼まれなくなったら揃ったとみなす。地図が
     * 何も頼まない（見えている範囲にタイルが無い）こともあるので、[RETIRE_TIMEOUT_MS] で
     * 打ち切って外す。
     */
    private fun retireWhenReplaced(
        old: TileOverlay,
        replacement: TileOverlay?,
    ) {
        retiring.add(old)
        val activity = replacement?.let { tileActivity[it] }
        coroutine.launch {
            val start = SystemClock.elapsedRealtime()
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (now - start >= RETIRE_TIMEOUT_MS) break
                val last = activity?.get() ?: 0L
                if (last > 0L && now - last >= RETIRE_QUIET_MS) break
                delay(RETIRE_POLL_MS)
            }
            if (retiring.remove(old)) {
                forget(old)
                old.remove()
            }
        }
    }

    override suspend fun onPostProcess() {}

    private fun addLayer(state: RasterLayerState): TileOverlay? {
        val tileSpec =
            resolveTileSpec(state) ?: run {
                Log.w(TAG, "addLayer: resolveTileSpec returned null for id=${state.id}")
                return null
            }
        val headerBuilder =
            Headers.Builder().also { builder ->
                state.extraHeaders?.let {
                    it.forEach { (name, value) ->
                        builder.add(name, value)
                    }
                }
            }

        if (state.userAgent.trim().isNotEmpty()) {
            headerBuilder.set("User-Agent", state.userAgent)
        } else {
            headerBuilder.set("User-Agent", RasterLayerState.DEFAULT_USER_AGENT)
        }
        val requestHeaders = headerBuilder.build()

        // Only this registry's local routes bypass HTTP. Remote raster
        // sources retain their headers, user agent and OkHttp behaviour.
        val server = if (tileSpec.template.startsWith("http://127.0.0.1:")) TileServerRegistry.get() else null
        val requests =
            if (server != null && tileSpec.template.startsWith("${server.baseUrl}/tiles/")) {
                GoogleLocalTileRequestQueue { url, cancelled -> server.renderLocalTile(url, cancelled) }.also {
                    it.updateZoom(
                        holder.map.cameraPosition.zoom
                            .toDouble(),
                    )
                }
            } else {
                null
            }
        val activity = AtomicLong(0L)
        val provider =
            object : TileProvider {
                private var firstTileLogged = false

                override fun getTile(
                    x: Int,
                    y: Int,
                    zoom: Int,
                ): Tile? {
                    if (!firstTileLogged) {
                        firstTileLogged = true
                    }
                    val schemeY =
                        if (tileSpec.scheme == TileScheme.TMS) {
                            val max = 1 shl zoom
                            (max - 1 - y)
                        } else {
                            y
                        }
                    val url =
                        tileSpec.template
                            .replace("{x}", x.toString())
                            .replace("{y}", schemeY.toString())
                            .replace("{z}", zoom.toString())

                    if (requests != null) {
                        // A cancelled/failed tile is retryable. NO_TILE would
                        // cache a permanent hole when this zoom is revisited.
                        val bytes = runCatching { requests.renderTile(url, zoom) }.getOrNull() ?: return null
                        activity.set(SystemClock.elapsedRealtime())
                        val rendered =
                            if (state.debug) {
                                addDebugOverlay(bytes, tileSpec.tileSize, x, schemeY, zoom, tileSpec.scheme)
                            } else {
                                bytes
                            }
                        return Tile(tileSpec.tileSize, tileSpec.tileSize, rendered)
                    }

                    val request: Request =
                        Request
                            .Builder()
                            .url(url)
                            .also { builder ->
                                builder.headers(requestHeaders)
                            }.build()

                    try {
                        okHttpClient.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) {
                                // Return NO_TILE if the request fails
                                return NO_TILE
                            }
                            // Get the image data as a byte array
                            val imageBytes: ByteArray = response.body.bytes()
                            val renderedBytes =
                                if (state.debug) {
                                    addDebugOverlay(
                                        input = imageBytes,
                                        tileSize = tileSpec.tileSize,
                                        x = x,
                                        y = schemeY,
                                        zoom = zoom,
                                        scheme = tileSpec.scheme,
                                    )
                                } else {
                                    imageBytes
                                }

                            activity.set(SystemClock.elapsedRealtime())
                            // Return a new Tile with the image data
                            return Tile(tileSpec.tileSize, tileSpec.tileSize, renderedBytes)
                        }
                    } catch (e: IOException) {
                        e.printStackTrace()
                        // Return NO_TILE in case of network error
                        return NO_TILE
                    }
                }
            }
        val detachable = DetachableTileProvider(provider)
        val options =
            TileOverlayOptions()
                .tileProvider(detachable)
                .zIndex(resolveOverlayZIndex(state))
                .transparency(opacityToTransparency(state.opacity))
                .visible(state.visible)
        val overlay = holder.map.addTileOverlay(options)
        if (overlay != null) {
            tileActivity[overlay] = activity
            providers[overlay] = detachable
        }
        if (requests != null) {
            if (overlay != null) localRequests[overlay] = requests else requests.close()
        }
        return overlay
    }

    private fun updateLayer(
        overlay: TileOverlay,
        state: RasterLayerState,
    ) {
        overlay.isVisible = state.visible
        overlay.transparency = opacityToTransparency(state.opacity)
        overlay.zIndex = resolveOverlayZIndex(state)
    }

    private fun resolveTileSpec(state: RasterLayerState): TileSpec? =
        when (val source = state.source) {
            is RasterLayerSource.UrlTemplate ->
                TileSpec(
                    template = source.template,
                    tileSize = source.tileSize,
                    scheme = source.scheme,
                )
            is RasterLayerSource.ArcGisService -> {
                val base = source.serviceUrl.trimEnd('/')
                TileSpec(
                    template = "$base/tile/{z}/{y}/{x}",
                    tileSize = RasterLayerSource.DEFAULT_TILE_SIZE,
                    scheme = TileScheme.XYZ,
                )
            }
            is RasterLayerSource.TileJson -> {
                Log.w("MapConductor", "Google Maps does not support TileJson raster sources.")
                null
            }
        }

    private fun opacityToTransparency(opacity: Float): Float =
        (1.0f - opacity.coerceIn(0.0f, 1.0f)).coerceIn(0.0f, 1.0f)

    /** SDK に渡すのはこれ。[detach] したあとは何も返さず、元のプロバイダも掴まない。 */
    private class DetachableTileProvider(
        @Volatile private var delegate: TileProvider?,
    ) : TileProvider {
        override fun getTile(
            x: Int,
            y: Int,
            zoom: Int,
        ): Tile? = delegate?.getTile(x, y, zoom) ?: NO_TILE

        fun detach() {
            delegate = null
        }
    }

    private data class TileSpec(
        val template: String,
        val tileSize: Int,
        val scheme: TileScheme,
    )

    private companion object {
        private const val TAG = "GoogleMapRasterLayerOverlayRenderer"

        /** 新しいオーバーレイへの依頼がこれだけ途切れたら、古い方を外す。 */
        private const val RETIRE_QUIET_MS = 150L

        /** 新しい方が何も頼まれなくても、古い方はこれだけ待って外す。 */
        private const val RETIRE_TIMEOUT_MS = 1_500L

        private const val RETIRE_POLL_MS = 30L
        private const val MARKER_TILE_RASTER_ID_PREFIX = "marker-tile-"
    }

    private fun addDebugOverlay(
        input: ByteArray,
        tileSize: Int,
        x: Int,
        y: Int,
        zoom: Int,
        scheme: TileScheme,
    ): ByteArray {
        val decoded =
            BitmapFactory.decodeByteArray(input, 0, input.size)
                ?: return input
        val bitmap =
            when {
                decoded.config != Bitmap.Config.ARGB_8888 ->
                    decoded.copy(Bitmap.Config.ARGB_8888, true).also {
                        decoded
                            .recycle()
                    }
                !decoded.isMutable -> decoded.copy(Bitmap.Config.ARGB_8888, true).also { decoded.recycle() }
                else -> decoded
            }

        val canvas = Canvas(bitmap)
        val strokePaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.MAGENTA
                strokeWidth = 2f
            }
        // Draw top and left edges prominently, plus full border.
        canvas.drawRect(0f, 0f, (tileSize - 1).toFloat(), (tileSize - 1).toFloat(), strokePaint)
        canvas.drawLine(0f, 0f, (tileSize - 1).toFloat(), 0f, strokePaint)
        canvas.drawLine(0f, 0f, 0f, (tileSize - 1).toFloat(), strokePaint)

        val textPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.MAGENTA
                textSize = 22f
                typeface = Typeface.MONOSPACE
                style = Paint.Style.FILL
            }
        val bgPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(140, 0, 0, 0)
                style = Paint.Style.FILL
            }

        val line1 = "z=$zoom x=$x y=$y ${scheme.name}"
        val line2 = "size=$tileSize bytes=${input.size}"
        val padding = 6f
        val lineHeight = textPaint.fontMetrics.run { (descent - ascent) }
        val boxW = maxOf(textPaint.measureText(line1), textPaint.measureText(line2)) + padding * 2
        val boxH = lineHeight * 2 + padding * 3
        canvas.drawRect(0f, 0f, boxW, boxH, bgPaint)
        val baseY = padding - textPaint.fontMetrics.ascent
        canvas.drawText(line1, padding, baseY, textPaint)
        canvas.drawText(line2, padding, baseY + lineHeight + padding, textPaint)

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }
}
