package io.pinglynx.feature.speedtest

import android.content.Context
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.SpeedtestDao
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.engine.network.SpeedtestEngine
import com.example.wiprober.engine.network.SpeedtestParsers
import com.example.wiprober.engine.network.SpeedtestProgress
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.flow.Flow

/**
 * Android-backed [SpeedtestDependencies] isolating [SpeedtestEngine] and [AppDatabase]
 * outside `@Composable` scopes.
 */
class AndroidSpeedtestDependencies(
    context: Context,
    private val dao: SpeedtestDao = AppDatabase.getInstance(context.applicationContext).speedtestDao(),
    private val engine: SpeedtestEngine = SpeedtestEngine(context.applicationContext, dao)
) : SpeedtestDependencies {

    override fun runTest(
        mode: SpeedtestMode,
        settings: MapperSettings,
        ssid: String,
        bssid: String,
        lanHostOverride: String?
    ): Flow<SpeedtestProgress> = engine.run(
        mode = mode,
        settings = settings,
        ssid = ssid,
        bssid = bssid,
        lanHostOverride = lanHostOverride
    )

    override fun observeHistory(limit: Int): Flow<List<SpeedtestRecord>> =
        dao.observeRecent(limit)

    override suspend fun saveResult(record: SpeedtestRecord): Long =
        dao.insert(record)

    override suspend fun deleteHistoryItem(id: Long): Int =
        dao.deleteById(id)

    override fun formatShareText(record: SpeedtestRecord): String =
        SpeedtestParsers.formatShareText(record)
}
