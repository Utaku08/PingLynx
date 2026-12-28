package io.pinglynx.feature.projects

import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectsViewModelTest {

    private class FakeStore : ProjectsStorePort {
        val items = mutableListOf(
            ProjectCardModel(
                id = "p-1",
                title = "Siège Paris",
                activeFloorName = "RDC",
                floorCount = 2,
                apCount = 14,
                measurementCount = 120,
                coveragePct = 88,
                origin = ProjectOrigin.IMPORTED_ESX,
                isCalibrated = true,
                lastOpenedAt = 100L
            ),
            ProjectCardModel(
                id = "p-2",
                title = "Entrepôt Lyon",
                activeFloorName = "Hall A",
                floorCount = 1,
                apCount = 6,
                measurementCount = 40,
                coveragePct = 70,
                origin = ProjectOrigin.NEW,
                isCalibrated = false,
                lastOpenedAt = 90L
            )
        )
        var unavailableCount: Int = 1
        var loadCatalogError: AppResult.Failure? = null
        var integrityError: AppResult.Failure? = null
        var exportCalledWith: Pair<String, String>? = null
        var lastPreflight: ExportPreflightResult? = null

        override suspend fun loadCatalog(): AppResult<ProjectsCatalogSnapshot> {
            loadCatalogError?.let { return it }
            return AppResult.Success(ProjectsCatalogSnapshot(items.toList(), unavailableCount))
        }

        override suspend fun createProject(
            floorplanSourceRef: String,
            displayName: String,
            projectName: String,
            floorName: String
        ): AppResult<ProjectCardModel> {
            val card = ProjectCardModel(
                id = "p-new",
                title = projectName,
                activeFloorName = floorName,
                floorCount = 1,
                apCount = 0,
                measurementCount = 0,
                coveragePct = null,
                origin = ProjectOrigin.NEW,
                isCalibrated = false,
                lastOpenedAt = 200L
            )
            items.add(0, card)
            return AppResult.Success(card)
        }

        override suspend fun importEsx(sourceRef: String): AppResult<ProjectCardModel> {
            val card = ProjectCardModel(
                id = "p-imp",
                title = "Import ESX",
                activeFloorName = "Floor 1",
                floorCount = 1,
                apCount = 10,
                measurementCount = 50,
                coveragePct = 95,
                origin = ProjectOrigin.IMPORTED_ESX,
                isCalibrated = true,
                lastOpenedAt = 210L
            )
            items.add(0, card)
            return AppResult.Success(card)
        }

        override suspend fun renameProject(projectId: String, newTitle: String): AppResult<ProjectCardModel> {
            val idx = items.indexOfFirst { it.id == projectId }
            if (idx < 0) return AppResult.Failure(ErrorCode.INVALID_INPUT, "Introuvable")
            val updated = items[idx].copy(title = newTitle)
            items[idx] = updated
            return AppResult.Success(updated)
        }

        override suspend fun deleteProject(projectId: String): AppResult<Unit> {
            val removed = items.removeAll { it.id == projectId }
            return if (removed) AppResult.Success(Unit)
            else AppResult.Failure(ErrorCode.INVALID_INPUT, "Introuvable")
        }

        override suspend fun inspectExportPreflight(projectId: String): AppResult<ExportPreflightResult> {
            lastPreflight?.let { return AppResult.Success(it) }
            val item = items.firstOrNull { it.id == projectId }
                ?: return AppResult.Failure(ErrorCode.INVALID_INPUT, "Introuvable")
            val uncalibrated = if (item.isCalibrated) emptyList() else listOf(item.activeFloorName)
            return AppResult.Success(ExportPreflightResult(item.id, item.title, uncalibrated))
        }

        override suspend fun exportEsx(projectId: String, destinationRef: String): AppResult<Unit> {
            exportCalledWith = projectId to destinationRef
            return AppResult.Success(Unit)
        }

        override suspend fun verifyBaseEsxIntegrity(projectId: String): AppResult<String> {
            integrityError?.let { return it }
            return AppResult.Success("base.esx intact (SHA-256 OK)")
        }

        override suspend fun openProject(projectId: String): AppResult<ProjectCardModel> {
            val item = items.firstOrNull { it.id == projectId }
                ?: return AppResult.Failure(ErrorCode.INVALID_INPUT, "Introuvable")
            return AppResult.Success(item)
        }
    }

    private class FakeSaf : ProjectsSafPort {
        override suspend fun resolveDisplayName(sourceRef: String): AppResult<String> =
            AppResult.Success("etage_rdc.png")
    }

    private fun newVm(store: FakeStore = FakeStore()): ProjectsViewModel =
        ProjectsViewModel(ProjectsDependencies(store, FakeSaf(), Dispatchers.Unconfined))

    @Test
    fun loadsCatalogAndUnavailableCount() {
        val vm = newVm()
        val s = vm.state.value
        assertEquals(2, s.projects.size)
        assertEquals(1, s.unavailableCount)
        assertEquals(false, s.isLoading)
        assertNull(s.degradedState)
    }

    @Test
    fun createsProjectAfterPickingFloorplan() = runBlocking {
        val store = FakeStore()
        val vm = newVm(store)
        vm.onFloorplanPicked("saf://floorplan/1")
        assertEquals("etage_rdc.png", vm.state.value.pendingFloorplanSelection?.displayName)

        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000) { vm.events.first() }
        }
        vm.createProject("Agence Lille", "RDC")
        val received = event.await()

        assertTrue(received is ProjectsEvent.ShowMessage)
        assertNull(vm.state.value.pendingFloorplanSelection)
        assertEquals("p-new", vm.state.value.projects.first().id)
    }

    @Test
    fun importsEsxAndRefreshesCatalog() = runBlocking {
        val vm = newVm()
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000) { vm.events.first() }
        }
        vm.importEsx("saf://esx/sample.esx")
        val received = event.await()

        assertTrue(received is ProjectsEvent.ShowMessage)
        assertEquals(3, vm.state.value.projects.size)
        assertEquals(ProjectOrigin.IMPORTED_ESX, vm.state.value.projects.first().origin)
    }

    @Test
    fun uncalibratedExportRequiresPreflightThenConfirms() = runBlocking {
        val vm = newVm()
        vm.requestExport("p-2")
        val pending = vm.state.value.pendingExportPreflight
        assertNotNull(pending)
        assertEquals(listOf("Hall A"), pending?.uncalibratedFloorNames)

        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000) { vm.events.first() }
        }
        vm.confirmUncalibratedExport()
        val received = event.await() as ProjectsEvent.LaunchSafCreateEsx

        assertNull(vm.state.value.pendingExportPreflight)
        assertEquals("p-2", received.projectId)
        assertEquals("Entrep_t_Lyon.esx", received.suggestedFileName)
    }

    @Test
    fun calibratedExportLaunchesSafDirectlyAndWritesDestination() = runBlocking {
        val store = FakeStore()
        store.lastPreflight = ExportPreflightResult("p-1", "Siège Paris", emptyList())
        val vm = newVm(store)

        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000) { vm.events.first() }
        }
        vm.requestExport("p-1")
        val received = event.await() as ProjectsEvent.LaunchSafCreateEsx

        assertNull(vm.state.value.pendingExportPreflight)
        assertEquals("p-1", received.projectId)

        vm.exportToDestination("p-1", "saf://export/out.esx")
        assertEquals("p-1" to "saf://export/out.esx", store.exportCalledWith)
    }

    @Test
    fun verifiesBaseEsxIntegritySuccessAndFailure() = runBlocking {
        val store = FakeStore()
        val vm = newVm(store)

        vm.verifyBaseEsxIntegrity("p-1")
        assertEquals("base.esx intact (SHA-256 OK)", vm.state.value.statusMessage)
        assertNull(vm.state.value.degradedState)

        store.integrityError = AppResult.Failure(ErrorCode.IO_FAILURE, "archive modifiée")
        vm.verifyBaseEsxIntegrity("p-1")
        assertEquals(DegradeCode.IO_ERROR, vm.state.value.degradedState?.code)
        assertTrue(vm.state.value.errorMessage?.contains("archive modifiée") == true)
    }

    @Test
    fun renamesDeletesAndOpensProjectInMapper() = runBlocking {
        val vm = newVm()
        vm.renameProject("p-1", "Siège Paris V2")
        assertEquals("Siège Paris V2", vm.state.value.projects.first { it.id == "p-1" }.title)

        val openEvent = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000) { vm.events.first() }
        }
        vm.openProjectInMapper("p-1")
        val opened = openEvent.await() as ProjectsEvent.OpenProjectInMapper
        assertEquals("p-1", opened.projectId)

        vm.deleteProject("p-2")
        assertEquals(1, vm.state.value.projects.size)
    }

    @Test
    fun loadCatalogFailurePopulatesDegradedState() {
        val store = FakeStore()
        store.loadCatalogError = AppResult.Failure(ErrorCode.IO_FAILURE, "disque illisible")
        val vm = newVm(store)

        assertEquals(false, vm.state.value.isLoading)
        assertEquals(DegradeCode.IO_ERROR, vm.state.value.degradedState?.code)
        assertTrue(vm.state.value.errorMessage?.contains("disque illisible") == true)
    }
}
