package com.example.wiprober.data.db

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Top-level multi-floor survey project persisted in SQLite. */
data class SiteProject(
    val id: Long = 0L,
    val client: String,
    val siteName: String,
    val createdAt: Long = System.currentTimeMillis()
)

/** Single floor survey belonging to a [SiteProject] (supports baseline vs. after diffs). */
data class FloorSurvey(
    val id: Long = 0L,
    val projectId: Long,
    val floorName: String,
    val levelIndex: Int = 0,
    val sessionPath: String = "",
    val floorplanUri: String? = null,
    val scaleMetersPerPx: Double? = null,
    val isBaseline: Boolean = false
)

/** Aggregate projection pairing a [SiteProject] with its ordered [FloorSurvey] rows. */
data class SiteProjectWithFloors(
    val project: SiteProject,
    val floors: List<FloorSurvey>
)

/** Reactive DAO contract for multi-floor [SiteProject] rows. */
interface SiteProjectDao {
    suspend fun insert(project: SiteProject): Long
    suspend fun update(project: SiteProject): Int
    suspend fun getById(id: Long): SiteProject?
    suspend fun getAll(limit: Int = 200): List<SiteProject>
    fun observeAll(limit: Int = 200): Flow<List<SiteProject>>
    suspend fun deleteById(id: Long): Int
}

/** Reactive DAO contract for [FloorSurvey] rows linked to a [SiteProject]. */
interface FloorSurveyDao {
    suspend fun insert(floor: FloorSurvey): Long
    suspend fun update(floor: FloorSurvey): Int
    suspend fun getById(id: Long): FloorSurvey?
    suspend fun getByProject(projectId: Long): List<FloorSurvey>
    fun observeByProject(projectId: Long): Flow<List<FloorSurvey>>
    suspend fun setBaseline(floorId: Long, isBaseline: Boolean): Int
    suspend fun getBaselineForLevel(projectId: Long, levelIndex: Int): FloorSurvey?
    suspend fun deleteById(id: Long): Int
}

/** Additive v1 -> v2 SQLite schema DDL for multi-floor site projects (zero data loss). */
internal object SiteProjectSchema {
    const val TABLE_SITE_PROJECTS = "site_projects"
    const val COL_ID = "id"
    const val COL_CLIENT = "client"
    const val COL_SITE_NAME = "site_name"
    const val COL_CREATED_AT = "created_at"

    const val TABLE_FLOOR_SURVEYS = "floor_surveys"
    const val COL_PROJECT_ID = "project_id"
    const val COL_FLOOR_NAME = "floor_name"
    const val COL_LEVEL_INDEX = "level_index"
    const val COL_SESSION_PATH = "session_path"
    const val COL_FLOORPLAN_URI = "floorplan_uri"
    const val COL_SCALE_M_PER_PX = "scale_meters_per_px"
    const val COL_IS_BASELINE = "is_baseline"

    val CREATE_STATEMENTS: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $TABLE_SITE_PROJECTS (
            $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
            $COL_CLIENT TEXT NOT NULL DEFAULT '',
            $COL_SITE_NAME TEXT NOT NULL,
            $COL_CREATED_AT INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_site_projects_created ON $TABLE_SITE_PROJECTS($COL_CREATED_AT DESC)",
        """
        CREATE TABLE IF NOT EXISTS $TABLE_FLOOR_SURVEYS (
            $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
            $COL_PROJECT_ID INTEGER NOT NULL REFERENCES $TABLE_SITE_PROJECTS($COL_ID) ON DELETE CASCADE,
            $COL_FLOOR_NAME TEXT NOT NULL,
            $COL_LEVEL_INDEX INTEGER NOT NULL DEFAULT 0,
            $COL_SESSION_PATH TEXT NOT NULL DEFAULT '',
            $COL_FLOORPLAN_URI TEXT,
            $COL_SCALE_M_PER_PX REAL,
            $COL_IS_BASELINE INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_floor_surveys_project_level ON $TABLE_FLOOR_SURVEYS($COL_PROJECT_ID, $COL_LEVEL_INDEX ASC, $COL_ID ASC)"
    )

    val MIGRATION_1_TO_2: List<String> = CREATE_STATEMENTS
}

internal class SiteProjectDaoImpl(private val db: AppDatabase) : SiteProjectDao {
    override suspend fun insert(project: SiteProject): Long = withContext(db.dispatchers.io) {
        val id = db.safeWrite("siteProject.insert", -1L) { sqlDb ->
            sqlDb.insert(SiteProjectSchema.TABLE_SITE_PROJECTS, null, project.toContentValues())
        }
        if (id >= 0L) db.bump(db.siteProjectTick)
        id
    }

    override suspend fun update(project: SiteProject): Int = withContext(db.dispatchers.io) {
        val rows = db.safeWrite("siteProject.update", 0) { sqlDb ->
            sqlDb.update(
                SiteProjectSchema.TABLE_SITE_PROJECTS,
                project.toContentValues(),
                "${SiteProjectSchema.COL_ID} = ?",
                arrayOf(project.id.toString())
            )
        }
        if (rows > 0) db.bump(db.siteProjectTick)
        rows
    }

    override suspend fun getById(id: Long): SiteProject? = withContext(db.dispatchers.io) {
        db.safeRead("siteProject.getById", null) { sqlDb ->
            sqlDb.query(
                SiteProjectSchema.TABLE_SITE_PROJECTS, null,
                "${SiteProjectSchema.COL_ID} = ?", arrayOf(id.toString()),
                null, null, null, "1"
            ).use { c -> if (c.moveToFirst()) c.toSiteProject() else null }
        }
    }

    override suspend fun getAll(limit: Int): List<SiteProject> = withContext(db.dispatchers.io) {
        queryAll(limit)
    }

    override fun observeAll(limit: Int): Flow<List<SiteProject>> =
        db.siteProjectTick.map { queryAll(limit) }.flowOn(db.dispatchers.io)

    override suspend fun deleteById(id: Long): Int = withContext(db.dispatchers.io) {
        val rows = db.safeWrite("siteProject.delete", 0) { sqlDb ->
            sqlDb.delete(
                SiteProjectSchema.TABLE_SITE_PROJECTS,
                "${SiteProjectSchema.COL_ID} = ?",
                arrayOf(id.toString())
            )
        }
        if (rows > 0) {
            db.bump(db.siteProjectTick)
            db.bump(db.floorSurveyTick)
        }
        rows
    }

    private fun queryAll(limit: Int): List<SiteProject> = db.safeRead("siteProject.queryAll", emptyList()) { sqlDb ->
        val out = ArrayList<SiteProject>()
        sqlDb.query(
            SiteProjectSchema.TABLE_SITE_PROJECTS, null, null, null, null, null,
            "${SiteProjectSchema.COL_CREATED_AT} DESC, ${SiteProjectSchema.COL_ID} DESC",
            db.clampLimit(limit).toString()
        ).use { c -> while (c.moveToNext()) out.add(c.toSiteProject()) }
        out
    }
}

internal class FloorSurveyDaoImpl(private val db: AppDatabase) : FloorSurveyDao {
    override suspend fun insert(floor: FloorSurvey): Long = withContext(db.dispatchers.io) {
        val id = db.safeWrite("floorSurvey.insert", -1L) { sqlDb ->
            sqlDb.insert(SiteProjectSchema.TABLE_FLOOR_SURVEYS, null, floor.toContentValues())
        }
        if (id >= 0L) db.bump(db.floorSurveyTick)
        id
    }

    override suspend fun update(floor: FloorSurvey): Int = withContext(db.dispatchers.io) {
        val rows = db.safeWrite("floorSurvey.update", 0) { sqlDb ->
            sqlDb.update(
                SiteProjectSchema.TABLE_FLOOR_SURVEYS,
                floor.toContentValues(),
                "${SiteProjectSchema.COL_ID} = ?",
                arrayOf(floor.id.toString())
            )
        }
        if (rows > 0) db.bump(db.floorSurveyTick)
        rows
    }

    override suspend fun getById(id: Long): FloorSurvey? = withContext(db.dispatchers.io) {
        db.safeRead("floorSurvey.getById", null) { sqlDb ->
            sqlDb.query(
                SiteProjectSchema.TABLE_FLOOR_SURVEYS, null,
                "${SiteProjectSchema.COL_ID} = ?", arrayOf(id.toString()),
                null, null, null, "1"
            ).use { c -> if (c.moveToFirst()) c.toFloorSurvey() else null }
        }
    }

    override suspend fun getByProject(projectId: Long): List<FloorSurvey> = withContext(db.dispatchers.io) {
        queryByProject(projectId)
    }

    override fun observeByProject(projectId: Long): Flow<List<FloorSurvey>> =
        db.floorSurveyTick.map { queryByProject(projectId) }.flowOn(db.dispatchers.io)

    override suspend fun setBaseline(floorId: Long, isBaseline: Boolean): Int = withContext(db.dispatchers.io) {
        val rows = db.safeWrite("floorSurvey.setBaseline", 0) { sqlDb ->
            val cv = ContentValues().apply {
                put(SiteProjectSchema.COL_IS_BASELINE, if (isBaseline) 1 else 0)
            }
            sqlDb.update(
                SiteProjectSchema.TABLE_FLOOR_SURVEYS,
                cv,
                "${SiteProjectSchema.COL_ID} = ?",
                arrayOf(floorId.toString())
            )
        }
        if (rows > 0) db.bump(db.floorSurveyTick)
        rows
    }

    override suspend fun getBaselineForLevel(projectId: Long, levelIndex: Int): FloorSurvey? =
        withContext(db.dispatchers.io) {
            db.safeRead("floorSurvey.getBaseline", null) { sqlDb ->
                sqlDb.query(
                    SiteProjectSchema.TABLE_FLOOR_SURVEYS, null,
                    "${SiteProjectSchema.COL_PROJECT_ID} = ? AND ${SiteProjectSchema.COL_LEVEL_INDEX} = ? AND ${SiteProjectSchema.COL_IS_BASELINE} = 1",
                    arrayOf(projectId.toString(), levelIndex.toString()),
                    null, null, "${SiteProjectSchema.COL_ID} DESC", "1"
                ).use { c -> if (c.moveToFirst()) c.toFloorSurvey() else null }
            }
        }

    override suspend fun deleteById(id: Long): Int = withContext(db.dispatchers.io) {
        val rows = db.safeWrite("floorSurvey.delete", 0) { sqlDb ->
            sqlDb.delete(
                SiteProjectSchema.TABLE_FLOOR_SURVEYS,
                "${SiteProjectSchema.COL_ID} = ?",
                arrayOf(id.toString())
            )
        }
        if (rows > 0) db.bump(db.floorSurveyTick)
        rows
    }

    private fun queryByProject(projectId: Long): List<FloorSurvey> =
        db.safeRead("floorSurvey.queryByProject", emptyList()) { sqlDb ->
            val out = ArrayList<FloorSurvey>()
            sqlDb.query(
                SiteProjectSchema.TABLE_FLOOR_SURVEYS, null,
                "${SiteProjectSchema.COL_PROJECT_ID} = ?", arrayOf(projectId.toString()),
                null, null,
                "${SiteProjectSchema.COL_LEVEL_INDEX} ASC, ${SiteProjectSchema.COL_ID} ASC"
            ).use { c -> while (c.moveToNext()) out.add(c.toFloorSurvey()) }
            out
        }
}

private fun SiteProject.toContentValues() = ContentValues().apply {
    put(SiteProjectSchema.COL_CLIENT, client.trim().take(128))
    put(SiteProjectSchema.COL_SITE_NAME, siteName.trim().take(128))
    put(SiteProjectSchema.COL_CREATED_AT, createdAt)
}

private fun FloorSurvey.toContentValues() = ContentValues().apply {
    put(SiteProjectSchema.COL_PROJECT_ID, projectId)
    put(SiteProjectSchema.COL_FLOOR_NAME, floorName.trim().take(128))
    put(SiteProjectSchema.COL_LEVEL_INDEX, levelIndex)
    put(SiteProjectSchema.COL_SESSION_PATH, sessionPath.trim().take(512))
    val cleanUri = floorplanUri?.trim()?.take(1024)
    if (cleanUri.isNullOrEmpty()) putNull(SiteProjectSchema.COL_FLOORPLAN_URI)
    else put(SiteProjectSchema.COL_FLOORPLAN_URI, cleanUri)
    val s = scaleMetersPerPx
    if (s != null && s.isFinite() && s > 0.0) put(SiteProjectSchema.COL_SCALE_M_PER_PX, s)
    else putNull(SiteProjectSchema.COL_SCALE_M_PER_PX)
    put(SiteProjectSchema.COL_IS_BASELINE, if (isBaseline) 1 else 0)
}

private fun Cursor.toSiteProject() = SiteProject(
    id = getLong(getColumnIndexOrThrow(SiteProjectSchema.COL_ID)),
    client = getString(getColumnIndexOrThrow(SiteProjectSchema.COL_CLIENT)).orEmpty(),
    siteName = getString(getColumnIndexOrThrow(SiteProjectSchema.COL_SITE_NAME)).orEmpty(),
    createdAt = getLong(getColumnIndexOrThrow(SiteProjectSchema.COL_CREATED_AT))
)

private fun Cursor.toFloorSurvey(): FloorSurvey {
    val uriIdx = getColumnIndexOrThrow(SiteProjectSchema.COL_FLOORPLAN_URI)
    val scaleIdx = getColumnIndexOrThrow(SiteProjectSchema.COL_SCALE_M_PER_PX)
    return FloorSurvey(
        id = getLong(getColumnIndexOrThrow(SiteProjectSchema.COL_ID)),
        projectId = getLong(getColumnIndexOrThrow(SiteProjectSchema.COL_PROJECT_ID)),
        floorName = getString(getColumnIndexOrThrow(SiteProjectSchema.COL_FLOOR_NAME)).orEmpty(),
        levelIndex = getInt(getColumnIndexOrThrow(SiteProjectSchema.COL_LEVEL_INDEX)),
        sessionPath = getString(getColumnIndexOrThrow(SiteProjectSchema.COL_SESSION_PATH)).orEmpty(),
        floorplanUri = if (isNull(uriIdx)) null else getString(uriIdx),
        scaleMetersPerPx = if (isNull(scaleIdx)) null else getDouble(scaleIdx),
        isBaseline = getInt(getColumnIndexOrThrow(SiteProjectSchema.COL_IS_BASELINE)) != 0
    )
}
