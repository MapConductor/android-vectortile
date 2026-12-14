package com.mapconductor.vectortile

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.sql.Connection
import java.sql.DriverManager

/**
 * `geopackage://` sources: the style rewritten to name tiles cut from the
 * file, for the renderer and for a map that draws the style itself, and
 * annotated for an offline package so it is rewritten later without the file.
 */
class GeoPackageSourcesTest {
    private val dir =
        kotlin.io.path
            .createTempDirectory("mc-gpkg-sources-")
            .toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    /** A point as a GeoPackage geometry blob: little-endian, srs 4326, no envelope. */
    private fun point(
        lon: Double,
        lat: Double,
    ): ByteArray =
        ByteBuffer
            .allocate(8 + 21)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(0x47)
            .put(0x50)
            .put(0)
            .put(1)
            .putInt(4326)
            .put(1)
            .putInt(1)
            .putDouble(lon)
            .putDouble(lat)
            .array()

    private fun Connection.exec(sql: String) = createStatement().use { it.executeUpdate(sql) }

    /** A GeoPackage with one feature table, `spots`: Tokyo Station, with an R-tree. */
    private fun write(file: File) {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { db ->
            db.exec(
                """CREATE TABLE gpkg_spatial_ref_sys (srs_name TEXT NOT NULL, srs_id INTEGER NOT NULL PRIMARY KEY,
                  organization TEXT NOT NULL, organization_coordsys_id INTEGER NOT NULL, definition TEXT NOT NULL, description TEXT)""",
            )
            db
                .exec(
                    "INSERT INTO gpkg_spatial_ref_sys VALUES ('WGS 84 geodetic', 4326, 'EPSG', 4326, 'GEOGCS[\"WGS 84\"]', NULL)",
                )
            db.exec(
                """CREATE TABLE gpkg_contents (table_name TEXT NOT NULL PRIMARY KEY, data_type TEXT NOT NULL, identifier TEXT UNIQUE,
                  description TEXT DEFAULT '', min_x DOUBLE, min_y DOUBLE, max_x DOUBLE, max_y DOUBLE, srs_id INTEGER)""",
            )
            db
                .exec(
                    "INSERT INTO gpkg_contents VALUES ('spots', 'features', 'spots', '', 139.7, 35.6, 139.8, 35.7, 4326)",
                )
            db.exec(
                """CREATE TABLE gpkg_geometry_columns (table_name TEXT NOT NULL, column_name TEXT NOT NULL,
                  geometry_type_name TEXT NOT NULL, srs_id INTEGER NOT NULL, z TINYINT NOT NULL, m TINYINT NOT NULL)""",
            )
            db.exec("INSERT INTO gpkg_geometry_columns VALUES ('spots', 'geom', 'POINT', 4326, 0, 0)")
            db.exec("CREATE TABLE spots (fid INTEGER PRIMARY KEY AUTOINCREMENT, geom BLOB, name TEXT)")
            db.prepareStatement("INSERT INTO spots (geom, name) VALUES (?, 'Tokyo Station')").use {
                it.setBytes(1, point(139.7671, 35.6812))
                it.executeUpdate()
            }
            db.exec("CREATE VIRTUAL TABLE rtree_spots_geom USING rtree(id, minx, maxx, miny, maxy)")
            db.exec("INSERT INTO rtree_spots_geom VALUES (1, 139.7671, 139.7671, 35.6812, 35.6812)")
        }
    }

    private fun style(file: File): String =
        JSONObject()
            .put("version", 8)
            .put(
                "sources",
                JSONObject()
                    .put("gpkg", JSONObject().put("type", "vector").put("url", "geopackage://${file.absolutePath}")),
            ).put(
                "layers",
                org.json
                    .JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "a")
                            .put("type", "circle")
                            .put("source", "gpkg")
                            .put("source-layer", "spots"),
                    ).put(
                        JSONObject()
                            .put("id", "b")
                            .put("type", "line")
                            .put("source", "gpkg")
                            .put("source-layer", "missing"),
                    ),
            ).toString()

    private fun source(styleJson: String): JSONObject =
        JSONObject(styleJson)
            .getJSONObject("sources")
            .getJSONObject("gpkg")

    // z16 tile of Tokyo Station, and one far from it.
    private val here = "16/58211/25806"
    private val elsewhere = "16/0/0"

    @Test
    fun aGeoPackageSourceBecomesTilesCutFromTheFile() {
        val file = File(dir, "a.gpkg").also(::write)
        GeoPackageSources(emptyMap()).use { sources ->
            val rewritten = source(sources.rewrite(style(file)))
            assertFalse(rewritten.has("url"))
            assertFalse("the change counter is not left for the map", rewritten.has("mapconductor:geopackage-change"))
            assertEquals(0, rewritten.getInt("minzoom"))
            assertEquals(18, rewritten.getInt("maxzoom"))
            assertEquals(
                listOf(139.7, 35.6, 139.8, 35.7),
                (0 until 4).map {
                    rewritten
                        .getJSONArray("bounds")
                        .getDouble(it)
                },
            )
            val template = rewritten.getJSONArray("tiles").getString(0)
            assertTrue(template, template.startsWith("mcgeopackage://") && template.endsWith("/{z}/{x}/{y}"))
            assertTrue(sources.owns(template))
            assertNotNull(sources.tile(template.replace("{z}/{x}/{y}", here)))
            assertNull(sources.tile(template.replace("{z}/{x}/{y}", elsewhere)))
            assertEquals(
                listOf("the GeoPackage at ${file.absolutePath} has no feature table named missing"),
                sources
                    .takeReports(),
            )
            assertEquals(emptyList<String>(), sources.takeReports())

            val served =
                source(sources.rewriteServedBy(style(file), "http://127.0.0.1:1/files/r"))
                    .getJSONArray("tiles")
                    .getString(0)
            val token = template.removePrefix("mcgeopackage://").substringBefore('/')
            assertEquals("http://127.0.0.1:1/files/r/geopackage/$token/{z}/{x}/{y}.mvt", served)
            assertNotNull(sources.servedFile("geopackage/$token/$here.mvt"))
            assertNull(sources.servedFile("pmtiles/$token/$here.mvt"))
        }
    }

    @Test
    fun anAnnotatedStyleIsRewrittenWithoutTheFile_andAWrittenFileGetsNewTiles() {
        val file = File(dir, "b.gpkg").also(::write)
        val (annotated, template) =
            GeoPackageSources(emptyMap()).use { sources ->
                val annotated = sources.annotate(style(file))
                assertTrue(source(annotated).getString("url").startsWith("geopackage://"))
                annotated to source(sources.rewrite(style(file))).getJSONArray("tiles").getString(0)
            }
        // Gone: an offline device and a remote file look the same from here.
        val moved = File(dir, "moved.gpkg")
        assertTrue(file.renameTo(moved))
        GeoPackageSources(emptyMap()).use { sources ->
            assertEquals(template, source(sources.rewrite(annotated)).getJSONArray("tiles").getString(0))
        }
        assertTrue(moved.renameTo(file))

        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use {
            it.exec("UPDATE spots SET name = 'Tokyo'")
        }
        GeoPackageSources(emptyMap()).use { sources ->
            assertNotEquals(template, source(sources.rewrite(style(file))).getJSONArray("tiles").getString(0))
        }
    }
}
