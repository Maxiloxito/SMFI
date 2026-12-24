package cl.smfi.repository

import cl.smfi.entity.TerritorialArea
import javax.sql.DataSource

internal const val OPERATIONAL_LEVELS_SQL = "'PUERTO', 'LUGAR', 'CALETA', 'PLANTA', 'UNIDAD'"

class CatalogRepository(private val dataSource: DataSource) {

    data class Stamp(val module: String, val version: Int, val updatedAt: String)

    fun stamps(): List<Stamp> =
        dataSource.query("SELECT module, version, updated_at FROM catalog_versions ORDER BY module") {
            Stamp(it.getString("module"), it.getInt("version"), it.getString("updated_at"))
        }

    fun stamp(module: String): Stamp? =
        dataSource.query("SELECT module, version, updated_at FROM catalog_versions WHERE module = ?", listOf(module)) {
            Stamp(it.getString("module"), it.getInt("version"), it.getString("updated_at"))
        }.firstOrNull()

    fun territorialAreas(): List<TerritorialArea> = areas(false)

    fun locations(): List<TerritorialArea> = areas(true)

    private fun areas(operational: Boolean): List<TerritorialArea> {
        val filter = if (operational) "IN" else "NOT IN"
        return dataSource.query(
            "SELECT code, name, level, parent_code FROM territorial_units WHERE active = TRUE " +
                "AND level $filter ($OPERATIONAL_LEVELS_SQL) ORDER BY level, name",
        ) {
            TerritorialArea(it.getString("code"), it.getString("name"), it.getString("level"), it.getString("parent_code"))
        }
    }
}
