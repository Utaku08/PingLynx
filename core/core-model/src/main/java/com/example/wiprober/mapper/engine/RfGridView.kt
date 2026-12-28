package com.example.wiprober.mapper.engine

/** Read-only pure-JVM spatial RSSI grid view shared by M4 (`HeatmapGrid`) and M5 (`WifiSecurityAuditor`). */
interface RfGridView {
    val cols: Int
    val rows: Int
    fun cellCenterX(col: Int): Double
    fun cellCenterY(row: Int): Double
    fun rssiFloatAt(col: Int, row: Int): Float
}
