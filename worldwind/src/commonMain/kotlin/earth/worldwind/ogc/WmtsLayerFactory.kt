package earth.worldwind.ogc

import com.eygraber.uri.Uri
import earth.worldwind.geom.Angle.Companion.toRadians
import earth.worldwind.geom.Ellipsoid
import earth.worldwind.geom.Location
import earth.worldwind.geom.Location.Companion.fromDegrees
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Sector.Companion.fromDegrees
import earth.worldwind.layer.cache.TileSourceFactoryAdapter
import earth.worldwind.layer.mercator.MercatorSector
import earth.worldwind.layer.mercator.MercatorTiledSurfaceImage
import earth.worldwind.ogc.WmtsTileFactory.Companion.TILE_COL_TEMPLATE
import earth.worldwind.ogc.WmtsTileFactory.Companion.TILE_MATRIX_TEMPLATE
import earth.worldwind.ogc.WmtsTileFactory.Companion.TILE_ROW_TEMPLATE
import earth.worldwind.ogc.wmts.WmtsCapabilities
import earth.worldwind.ogc.wmts.WmtsLayer
import earth.worldwind.ogc.wmts.WmtsTileMatrixSet
import earth.worldwind.shape.TiledSurfaceImage
import earth.worldwind.util.LevelSet
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.WARN
import earth.worldwind.util.Logger.logMessage
import earth.worldwind.util.Logger.makeMessage
import earth.worldwind.util.http.DefaultHttpClient
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import nl.adaptivity.xmlutil.serialization.XML
import kotlin.math.abs

object WmtsLayerFactory {
    private const val SERVICE = "WMTS"
    private const val VERSION = "1.0.0"
    private const val PIXEL_SIZE = 0.28E-3 // Standardized rendering pixel size (0.28mm)
    private const val STYLE_TEMPLATE = "{style}"
    private const val TILE_MATRIX_SET_TEMPLATE = "{TileMatrixSet}"
    private val compatibleImageFormats = listOf("image/png", "image/jpg", "image/jpeg", "image/gif", "image/bmp")
    /** EPSG:3857 and the older codes servers still give it, written in any of the usual URN / URL / short forms. */
    private val webMercatorCodes = setOf("3857", "900913", "3785", "102100", "102113")
    /** Half the width of the Web Mercator world in metres: the standard grid's top left corner is (-it, it). */
    private const val WEB_MERCATOR_HALF_WORLD = 20037508.342789244
    /** Metres the top left corner may be off the standard one: servers round it to a few decimals. */
    private const val CORNER_TOLERANCE = 1.0
    /** Relative error allowed between a matrix's width from its scale and the world's: servers round scales. */
    private const val SCALE_TOLERANCE = 0.01
    private val xml = XML.v1 { policy { ignoreUnknownChildren() } }

    /**
     * Create a WMTS tiled image layer (cache-agnostic).
     *
     * Capabilities resolution is offline-first: [serviceMetadata] (caller-supplied XML) is
     * used when present and it deserializes cleanly; only when it is missing, blank, or
     * undecodable does the factory issue an online `GetCapabilities` request. The cache
     * subsystem is not consulted here — see the canonical 2-step
     * `factory + ContentManager.attachCache` pattern.
     *
     * The layer is built on a CRS84 / EPSG:4326 tile matrix set when the layer offers one, and
     * otherwise on a Web Mercator (EPSG:3857) set on the standard world grid, as
     * `GoogleMapsCompatible` is; any other set fails with "Tile Schemes Not Compatible".
     */
    suspend fun createLayer(
        serviceAddress: String, layerName: String,
        displayName: String? = null,
        serviceMetadata: String? = null,
    ): WmtsImageLayer {
        require(serviceAddress.isNotEmpty()) {
            logMessage(ERROR, "WmtsLayerFactory", "createLayer", "missingServiceAddress")
        }
        require(layerName.isNotEmpty()) {
            logMessage(ERROR, "WmtsLayerFactory", "createLayer", "missingLayerNames")
        }
        val (xmlText, capabilities) = resolveCapabilities(serviceAddress, serviceMetadata)
        val layer = capabilities.getLayer(layerName)
        requireNotNull(layer) {
            makeMessage("WmtsLayerFactory", "createLayer", "Specified layer name was not found")
        }
        // A geographic set first, so layers that offer both projections keep drawing as before
        val tileMatrixSet = determineCompatibleTileMatrixSet(layer.layerSupportedTileMatrixSets)
        if (tileMatrixSet != null) {
            val (template, imageFormat) = resolveTemplateAndFormat(layer, tileMatrixSet.identifier)
            val surfaceImage = createWmtsSurfaceImage(layer, tileMatrixSet, template, imageFormat)
            return createWmtsImageLayer(serviceAddress, xmlText, layer, imageFormat, displayName, surfaceImage)
        }
        val mercatorSet = determineWebMercatorTileMatrixSet(layer.layerSupportedTileMatrixSets) ?: error(
            makeMessage("WmtsLayerFactory", "createLayer", "Tile Schemes Not Compatible")
        )
        val (template, imageFormat) = resolveTemplateAndFormat(layer, mercatorSet.identifier)
        val surfaceImage = createWebMercatorSurfaceImage(layer, mercatorSet, template, imageFormat)
        return createWmtsImageLayer(serviceAddress, xmlText, layer, imageFormat, displayName, surfaceImage)
    }

    /**
     * Attempts to retrieve a Web Map Tile Service (WMTS) capabilities
     *
     * @param serviceAddress the WMTS service address
     * @return WMTS 1.0.0 map service capabilities
     */
    suspend fun getCapabilities(serviceAddress: String) = decodeWmtsCapabilities(getCapabilitiesXml(serviceAddress))

    /**
     * Issue a `GetCapabilities` request and return the raw XML. Exposed so cache-aware
     * helpers can short-circuit to a persisted copy without paying for a parse round-trip.
     */
    suspend fun getCapabilitiesXml(serviceAddress: String) = DefaultHttpClient().use { httpClient ->
        val serviceUri = Uri.parse(serviceAddress).buildUpon()
            .appendQueryParameter("VERSION", VERSION)
            .appendQueryParameter("SERVICE", SERVICE)
            .appendQueryParameter("REQUEST", "GetCapabilities")
            .build()
        httpClient.get(serviceUri.toString()) { expectSuccess = true }.bodyAsText()
    }

    private suspend fun decodeWmtsCapabilities(xmlText: String) = withContext(Dispatchers.Default) {
        xml.decodeFromString<WmtsCapabilities>(xmlText)
    }

    /**
     * Resolve the capabilities offline-first. Use [serviceMetadata] when it is present and
     * deserializes cleanly; otherwise — missing, blank, or undecodable — issue an online
     * `GetCapabilities` request. Returns the XML actually used together with its parsed
     * form so the caller persists the exact metadata it built the layer from.
     */
    private suspend fun resolveCapabilities(
        serviceAddress: String, serviceMetadata: String?,
    ): Pair<String, WmtsCapabilities> {
        serviceMetadata?.takeIf { it.isNotBlank() }?.let { stored ->
            runCatching { stored to decodeWmtsCapabilities(stored) }.onFailure {
                logMessage(
                    WARN, "WmtsLayerFactory", "resolveCapabilities",
                    "Stored WMTS capabilities failed to deserialize (${it.message}); fetching online"
                )
            }.getOrNull()?.let { return it }
        }
        val online = getCapabilitiesXml(serviceAddress)
        return online to decodeWmtsCapabilities(online)
    }

    private fun createWmtsImageLayer(
        serviceAddress: String, serviceMetadata: String, wmtsLayer: WmtsLayer,
        imageFormat: String, name: String?, tiledSurfaceImage: TiledSurfaceImage,
    ) = WmtsImageLayer(
        serviceAddress = serviceAddress,
        serviceMetadata = serviceMetadata,
        layerName = wmtsLayer.identifier,
        imageFormat = imageFormat,
        name = name ?: wmtsLayer.title,
        tiledSurfaceImage = tiledSurfaceImage,
    )

    private fun createWmtsSurfaceImage(
        wmtsLayer: WmtsLayer, tileMatrixSet: TileMatrixSet, template: String, imageFormat: String,
    ): TiledSurfaceImage {
        val levelSet = createWmtsLevelSet(wmtsLayer, tileMatrixSet)
        val networkSource = WmtsTileSource(
            template = template,
            tileMatrixIdentifiers = tileMatrixSet.tileMatrices,
            imageFormat = imageFormat,
        )
        val tileFactory = TileSourceFactoryAdapter(networkSource, imageFormat)
        return TiledSurfaceImage(tileFactory, levelSet)
    }

    /**
     * A Web Mercator layer on the existing Mercator tiling: level `i` is the set's `i`-th tile
     * matrix, so [WmtsTileSource] maps its `(z, x, y)` straight onto TileMatrix, TileCol and
     * TileRow, and [TileSourceFactoryAdapter] reprojects each tile as it does for XYZ layers.
     * The sector is the layer's WGS84 bounding box within the Mercator latitudes, so no tile is
     * asked for outside the data.
     */
    private fun createWebMercatorSurfaceImage(
        wmtsLayer: WmtsLayer, tileMatrixSet: WebMercatorTileMatrixSet, template: String, imageFormat: String,
    ): TiledSurfaceImage {
        val tileOrigin = MercatorSector()
        val sector = wmtsLayer.wgs84BoundingBox?.sector?.let { box ->
            Sector(box).takeIf { it.intersect(tileOrigin) }?.let { MercatorSector.fromSector(it) }
        } ?: MercatorSector()
        val divisor = 1 shl tileMatrixSet.firstZoom
        val levelSet = LevelSet(
            sector, tileOrigin, Location(tileOrigin.deltaLatitude / divisor, tileOrigin.deltaLongitude / divisor),
            tileMatrixSet.tileMatrices.size, tileMatrixSet.tileSize, tileMatrixSet.tileSize,
        )
        val networkSource = WmtsTileSource(
            template = template,
            tileMatrixIdentifiers = tileMatrixSet.tileMatrices,
            imageFormat = imageFormat,
        )
        return MercatorTiledSurfaceImage(TileSourceFactoryAdapter(networkSource, imageFormat), levelSet)
    }

    /** Pick a RESTful ResourceURL template if available, falling back to KVP. Returns
     *  `(template, imageFormat)` for [WmtsTileSource]. */
    private fun resolveTemplateAndFormat(wmtsLayer: WmtsLayer, tileMatrixSetIdentifier: String): Pair<String, String> {
        for (resourceUrl in wmtsLayer.resourceUrls) if (compatibleImageFormats.contains(resourceUrl.format)) {
            val template = resourceUrl.template
                // Servers spell it {style} or {Style}
                .replace(STYLE_TEMPLATE, wmtsLayer.styles[0].identifier, ignoreCase = true)
                .replace(TILE_MATRIX_SET_TEMPLATE, tileMatrixSetIdentifier)
            return template to resourceUrl.format
        }
        val baseUrl = determineKvpUrl(wmtsLayer)
        if (baseUrl != null) {
            val imageFormat = compatibleImageFormats.firstOrNull { format -> wmtsLayer.formats.contains(format) } ?: error(
                makeMessage("WmtsLayerFactory", "resolveTemplateAndFormat", "Image Formats Not Compatible")
            )
            val styleIdentifier = wmtsLayer.styles[0].identifier
            val template = buildWmtsKvpTemplate(
                baseUrl, wmtsLayer.identifier, imageFormat, styleIdentifier, tileMatrixSetIdentifier
            )
            return template to imageFormat
        }
        error(makeMessage("WmtsLayerFactory", "resolveTemplateAndFormat", "No KVP Get Support"))
    }

    private fun createWmtsLevelSet(wmtsLayer: WmtsLayer, tileMatrixSet: TileMatrixSet) = with(tileMatrixSet) {
        val sector = wmtsLayer.wgs84BoundingBox?.sector ?: error(
            makeMessage(
                "WmtsLayerFactory", "createWmtsLevelSet",
                "WGS84BoundingBox not defined for layer: " + wmtsLayer.identifier
            )
        )
        val pixelSpan = scaleDenominator / toRadians(Ellipsoid.WGS84.semiMajorAxis) * PIXEL_SIZE
        val tileSpanX = tileWidth * pixelSpan
        val tileSpanY = tileHeight * pixelSpan
        val maxX = minX + tileSpanX * matrixWidth
        val minY = maxY - tileSpanY * matrixHeight
        val deltaX = maxX - minX
        val deltaY = maxY - minY
        LevelSet(
            sector, fromDegrees(minY, minX, deltaY, deltaX),
            fromDegrees(deltaY / matrixHeight, deltaX / matrixWidth),
            tileMatrices.size, tileWidth, tileHeight
        )
    }

    private fun buildWmtsKvpTemplate(
        kvpServiceAddress: String, layer: String, format: String, styleIdentifier: String, tileMatrixSet: String
    ) = Uri.parse(kvpServiceAddress).buildUpon()
        .appendQueryParameter("VERSION", VERSION)
        .appendQueryParameter("SERVICE", SERVICE)
        .appendQueryParameter("REQUEST", "GetTile")
        .appendQueryParameter("LAYER", layer)
        .appendQueryParameter("STYLE", styleIdentifier)
        .appendQueryParameter("FORMAT", format)
        .appendQueryParameter("TILEMATRIXSET", tileMatrixSet)
        .build().toString() + "&TILEMATRIX=$TILE_MATRIX_TEMPLATE&TILEROW=$TILE_ROW_TEMPLATE&TILECOL=$TILE_COL_TEMPLATE"

    private fun determineCompatibleTileMatrixSet(tileMatrixSets: List<WmtsTileMatrixSet>): TileMatrixSet? {
        // Iterate through each provided tile matrix set
        for (tileMatrixSet in tileMatrixSets) {
            // Determine if there is a TileMatrixSet that matches our Coordinate System compatibility and tiling scheme
            val directAxisOrder = when (tileMatrixSet.supportedCrs) {
                "urn:ogc:def:crs:OGC:1.3:CRS84", "http://www.opengis.net/def/crs/OGC/1.3/CRS84" -> true
                "urn:ogc:def:crs:EPSG::4326", "urn:ogc:def:crs:EPSG:6.3:4326" -> false
                else -> continue // The provided tile matrix set should adhere to either EPGS:4326 or CRS84
            }
            val tileMatrices = mutableListOf<String>()
            var minX = 0.0
            var maxY = 0.0
            var scaleDenominator = 0.0
            var tileWidth = 0
            var tileHeight = 0
            var matrixWidth = 0
            var matrixHeight = 0
            var previousHeight = 0
            var previousWidth = 0
            var previousCorner: String? = null
            // Walk through the associated tile matrices and check for compatibility with WWA tiling scheme
            for (tileMatrix in tileMatrixSet.tileMatrices) {
                // Check and parse top left corner values
                if (previousCorner != null && tileMatrix.topLeftCorner != previousCorner) continue
                val topLeftCorner = tileMatrix.topLeftCorner.split("\\s+".toRegex())
                if (topLeftCorner.size != 2) continue

                // Check tile size equals for all tile matrices
                if (tileWidth != 0 && tileWidth != tileMatrix.tileWidth) continue
                if (tileHeight != 0 && tileHeight != tileMatrix.tileHeight) continue

                // Ensure quad division behavior from previous tile matrix
                if (previousWidth != 0 && 2 * previousWidth != tileMatrix.matrixWidth) break
                if (previousHeight != 0 && 2 * previousHeight != tileMatrix.matrixHeight) break

                // Remember the first level parameters
                if (tileMatrices.isEmpty()) {
                    try {
                        if (directAxisOrder) {
                            minX = topLeftCorner[0].toDouble()
                            maxY = topLeftCorner[1].toDouble()
                        } else {
                            minX = topLeftCorner[1].toDouble()
                            maxY = topLeftCorner[0].toDouble()
                        }
                    } catch (e: NumberFormatException) {
                        logMessage(
                            WARN, "WmtsLayerFactory", "determineTileSchemeCompatibleTileMatrixSet",
                            "Unable to parse TopLeftCorner values"
                        )
                        continue
                    }
                    scaleDenominator = tileMatrix.scaleDenominator
                    tileWidth = tileMatrix.tileWidth
                    tileHeight = tileMatrix.tileHeight
                    matrixWidth = tileMatrix.matrixWidth
                    matrixHeight = tileMatrix.matrixHeight
                }

                // And add compatible tile matrix
                tileMatrices.add(tileMatrix.identifier)
                previousHeight = tileMatrix.matrixHeight
                previousWidth = tileMatrix.matrixWidth
                previousCorner = tileMatrix.topLeftCorner
            }

            // Return the first compatible tile matrix set
            if (tileMatrices.isNotEmpty()) return TileMatrixSet(
                tileMatrixSet.identifier, tileMatrices, scaleDenominator, minX, maxY,
                tileWidth, tileHeight, matrixWidth, matrixHeight
            )
        }
        return null
    }

    /**
     * The first Web Mercator set on the standard world grid, as `GoogleMapsCompatible` is: square
     * tiles of one size, the top left corner at the world's, and matrices of `2^z × 2^z` tiles,
     * each twice the previous one across, that cover the whole world at their scale. Matrices are
     * taken coarsest first and up to the first one that breaks the pattern.
     */
    private fun determineWebMercatorTileMatrixSet(tileMatrixSets: List<WmtsTileMatrixSet>): WebMercatorTileMatrixSet? {
        for (tileMatrixSet in tileMatrixSets) {
            if (!isWebMercatorCrs(tileMatrixSet.supportedCrs)) continue
            val tileMatrices = mutableListOf<String>()
            var tileSize = 0
            var firstZoom = 0
            var previousWidth = 0
            for (tileMatrix in tileMatrixSet.tileMatrices.sortedByDescending { it.scaleDenominator }) {
                val width = tileMatrix.matrixWidth
                val isOnGrid = tileMatrix.tileWidth > 0 && tileMatrix.tileWidth == tileMatrix.tileHeight &&
                    width > 0 && width == tileMatrix.matrixHeight && width and (width - 1) == 0 &&
                    (tileSize == 0 || tileMatrix.tileWidth == tileSize) &&
                    (previousWidth == 0 || width == 2 * previousWidth) &&
                    isWorldCorner(tileMatrix.topLeftCorner) &&
                    coversWorld(tileMatrix.scaleDenominator, tileMatrix.tileWidth, width)
                if (!isOnGrid) break
                if (tileMatrices.isEmpty()) {
                    tileSize = tileMatrix.tileWidth
                    firstZoom = width.countTrailingZeroBits()
                }
                tileMatrices.add(tileMatrix.identifier)
                previousWidth = width
            }
            if (tileMatrices.isNotEmpty()) {
                return WebMercatorTileMatrixSet(tileMatrixSet.identifier, tileMatrices, firstZoom, tileSize)
            }
        }
        return null
    }

    /** Whether [crs] names Web Mercator: an EPSG (or ESRI) code from [webMercatorCodes] at its end. */
    private fun isWebMercatorCrs(crs: String): Boolean {
        val code = crs.trim().substringAfterLast(':').substringAfterLast('/')
        return code in webMercatorCodes && (crs.contains("EPSG", ignoreCase = true) || crs.contains("ESRI", ignoreCase = true))
    }

    /** Whether [topLeftCorner], easting then northing, is the Web Mercator world's top left corner. */
    private fun isWorldCorner(topLeftCorner: String): Boolean {
        val values = topLeftCorner.trim().split("\\s+".toRegex()).mapNotNull { it.toDoubleOrNull() }
        return values.size == 2 && abs(values[0] + WEB_MERCATOR_HALF_WORLD) <= CORNER_TOLERANCE &&
            abs(values[1] - WEB_MERCATOR_HALF_WORLD) <= CORNER_TOLERANCE
    }

    /** Whether [matrixWidth] tiles of [tileWidth] pixels at [scaleDenominator] span the Web Mercator world. */
    private fun coversWorld(scaleDenominator: Double, tileWidth: Int, matrixWidth: Int): Boolean {
        val span = scaleDenominator * PIXEL_SIZE * tileWidth * matrixWidth
        return abs(span / (2 * WEB_MERCATOR_HALF_WORLD) - 1.0) <= SCALE_TOLERANCE
    }

    /**
     * Conducts a simple search through the [WmtsLayer]s distributed computing platform resources for a URL which
     * supports KVP queries to the WMTS. This method only looks at the first entry of every array of the layers 'GET'
     * retrieval methods.
     *
     * @param layer the [WmtsLayer] to search for KVP support
     *
     * @return the URL for the supported KVP or null if KVP or 'GET' method isn't provided by the layer
     */
    private fun determineKvpUrl(layer: WmtsLayer): String? {
        val capabilities = layer.capabilities
        val operationsMetadata = capabilities.operationsMetadata ?: return null
        val getTileOperation = operationsMetadata.getTile ?: return null
        val dcp = getTileOperation.dcps
        if (dcp.isEmpty()) return null
        val getMethods = dcp[0].getMethods
        if (getMethods.isEmpty()) return null
        val constraints = getMethods[0].constraints
        if (constraints.isEmpty()) return null
        val allowedValues = constraints[0].allowedValues
        return if (allowedValues.contains("KVP")) getMethods[0].url else null
    }

    /** A Web Mercator set on the standard grid: its matrices coarsest first, the first one `2^firstZoom` tiles across. */
    private class WebMercatorTileMatrixSet(
        val identifier: String,
        val tileMatrices: List<String>,
        val firstZoom: Int,
        val tileSize: Int,
    )

    private class TileMatrixSet(
        val identifier: String,
        val tileMatrices: List<String>,
        val scaleDenominator: Double,
        val minX: Double,
        val maxY: Double,
        val tileWidth: Int,
        val tileHeight: Int,
        val matrixWidth: Int,
        val matrixHeight: Int,
    )
}
