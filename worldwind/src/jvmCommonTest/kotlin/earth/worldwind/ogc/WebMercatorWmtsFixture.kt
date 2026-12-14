package earth.worldwind.ogc

/** Capabilities documents with a Web Mercator tile matrix set, for the WMTS factory and cache tests. */
object WebMercatorWmtsFixture {
    const val ZOOMS = 6

    suspend fun createLayer(xml: String) = WmtsLayerFactory.createLayer(
        serviceAddress = "https://tiles.example/wmts", layerName = "layer", serviceMetadata = xml,
    )

    class MatrixSet(val identifier: String, val xml: String)

    /** A Web Mercator set on the standard grid, 256-pixel tiles, zooms [firstZoom] until [ZOOMS]. */
    fun googleMapsCompatible(
        crs: String = "urn:ogc:def:crs:EPSG::3857", firstZoom: Int = 0,
        corner: String = "-20037508.3427892 20037508.3427892", offGridFrom: Int = Int.MAX_VALUE,
    ): MatrixSet {
        val matrices = (firstZoom until ZOOMS).joinToString("\n") { z ->
            // Past offGridFrom the matrices stop doubling
            val width = if (z >= offGridFrom) 3 shl z else 1 shl z
            """
            <TileMatrix>
                <ows:Identifier>$z</ows:Identifier>
                <ScaleDenominator>${559082264.0287178 / (1 shl z)}</ScaleDenominator>
                <TopLeftCorner>$corner</TopLeftCorner>
                <TileWidth>256</TileWidth>
                <TileHeight>256</TileHeight>
                <MatrixWidth>$width</MatrixWidth>
                <MatrixHeight>$width</MatrixHeight>
            </TileMatrix>
            """
        }
        return MatrixSet("GoogleMapsCompatible", """
        <TileMatrixSet>
            <ows:Identifier>GoogleMapsCompatible</ows:Identifier>
            <ows:SupportedCRS>$crs</ows:SupportedCRS>
            $matrices
        </TileMatrixSet>
        """)
    }

    /** A CRS84 set of two levels, 2 × 1 then 4 × 2 tiles. */
    fun worldCrs84() = MatrixSet("WorldCRS84", """
        <TileMatrixSet>
            <ows:Identifier>WorldCRS84</ows:Identifier>
            <ows:SupportedCRS>urn:ogc:def:crs:OGC:1.3:CRS84</ows:SupportedCRS>
            <TileMatrix>
                <ows:Identifier>0</ows:Identifier>
                <ScaleDenominator>279541132.0143589</ScaleDenominator>
                <TopLeftCorner>-180 90</TopLeftCorner>
                <TileWidth>256</TileWidth>
                <TileHeight>256</TileHeight>
                <MatrixWidth>2</MatrixWidth>
                <MatrixHeight>1</MatrixHeight>
            </TileMatrix>
            <TileMatrix>
                <ows:Identifier>1</ows:Identifier>
                <ScaleDenominator>139770566.00717944</ScaleDenominator>
                <TopLeftCorner>-180 90</TopLeftCorner>
                <TileWidth>256</TileWidth>
                <TileHeight>256</TileHeight>
                <MatrixWidth>4</MatrixWidth>
                <MatrixHeight>2</MatrixHeight>
            </TileMatrix>
        </TileMatrixSet>
    """)

    /** Capabilities with one layer, "layer", over [bbox] (Austria by default), linked to every set in [sets]. */
    fun capabilities(sets: List<MatrixSet>, restful: Boolean = true, bbox: String = "9.5 46.3 17.2 49.1"): String {
        val (west, south, east, north) = bbox.split(" ")
        val links = sets.joinToString("\n") { "<TileMatrixSetLink><TileMatrixSet>${it.identifier}</TileMatrixSet></TileMatrixSetLink>" }
        val resourceUrl = if (!restful) "" else """
            <ResourceURL format="image/png" resourceType="tile"
                template="https://tiles.example/layer/{style}/{TileMatrixSet}/{TileMatrix}/{TileRow}/{TileCol}.png"/>
        """
        return """<?xml version="1.0" encoding="UTF-8"?>
<Capabilities xmlns="http://www.opengis.net/wmts/1.0" xmlns:ows="http://www.opengis.net/ows/1.1"
              xmlns:xlink="http://www.w3.org/1999/xlink" version="1.0.0">
    <ows:OperationsMetadata>
        <ows:Operation name="GetTile">
            <ows:DCP>
                <ows:HTTP>
                    <ows:Get xlink:href="https://tiles.example/wmts?">
                        <ows:Constraint name="GetEncoding">
                            <ows:AllowedValues>
                                <ows:Value>KVP</ows:Value>
                            </ows:AllowedValues>
                        </ows:Constraint>
                    </ows:Get>
                </ows:HTTP>
            </ows:DCP>
        </ows:Operation>
    </ows:OperationsMetadata>
    <Contents>
        <Layer>
            <ows:Title>Layer</ows:Title>
            <ows:WGS84BoundingBox>
                <ows:LowerCorner>$west $south</ows:LowerCorner>
                <ows:UpperCorner>$east $north</ows:UpperCorner>
            </ows:WGS84BoundingBox>
            <ows:Identifier>layer</ows:Identifier>
            <Style isDefault="true">
                <ows:Identifier>default</ows:Identifier>
            </Style>
            <Format>image/png</Format>
            $links
            $resourceUrl
        </Layer>
        ${sets.joinToString("\n") { it.xml }}
    </Contents>
</Capabilities>
"""
    }
}
