package homer.app.services

import homer.app.exceptions.ServerDrainingException
import homer.app.models.ProcessStatus
import homer.app.services.persistence.ProcessRecordReads
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for how a start is let in: the gate it parks behind, and the server-derived-parent flag
 * that admits it without probing a row it may not read (ADR-0092, ADR-0102).
 */
class StartAdmissionTest {
    private val maintenanceGate = mockk<MaintenanceModeService>(relaxed = true)
    private val processReads = mockk<ProcessRecordReads>(relaxed = true)
    private val admission = StartAdmission(maintenanceGate = maintenanceGate, processReads = processReads)

    @AfterEach
    fun teardown() = unmockkAll()

    @Test
    fun `gated runs admitted work without touching the gate`() =
        runTest {
            val result = admission.gated(owner = "alice", admitted = true) { 7 }

            assertEquals(7, result)
            verify(exactly = 0) { maintenanceGate.isDraining() }
            coVerify(exactly = 0) { maintenanceGate.awaitRelease(any()) }
        }

    @Test
    fun `gated refuses an unadmitted start while the server drains`() =
        runTest {
            every { maintenanceGate.isDraining() } returns true

            assertFailsWith<ServerDrainingException> { admission.gated(owner = "alice") { 7 } }
        }

    @Test
    fun `gated parks an unadmitted start and releases its slot`() =
        runTest {
            var released = false
            every { maintenanceGate.isDraining() } returns false
            coEvery { maintenanceGate.awaitRelease("alice") } returns MaintenanceSlot { released = true }

            val result = admission.gated(owner = "alice") { 7 }

            assertEquals(7, result)
            assertTrue(released, "the slot must be released after the start returns")
        }

    @Test
    fun `admittedByLiveParent reads no row for a caller-supplied parent`() =
        runTest {
            val admitted = admission.admittedByLiveParent(serverDerivedParent = false, parentProcessId = 5)

            assertFalse(admitted)
            coVerify(exactly = 0) { processReads.getProcessStatus(any()) }
        }

    @Test
    fun `admittedByLiveParent reads no row while the mode is off`() =
        runTest {
            every { maintenanceGate.isEnabled() } returns false
            every { maintenanceGate.isDraining() } returns false

            val admitted = admission.admittedByLiveParent(serverDerivedParent = true, parentProcessId = 5)

            assertFalse(admitted)
            coVerify(exactly = 0) { processReads.getProcessStatus(any()) }
        }

    @Test
    fun `admittedByLiveParent admits only a server-derived parent that is still WORKING`() =
        runTest {
            every { maintenanceGate.isEnabled() } returns true
            coEvery { processReads.getProcessStatus(5) } returns ProcessStatus.WORKING

            assertTrue(admission.admittedByLiveParent(serverDerivedParent = true, parentProcessId = 5))

            coEvery { processReads.getProcessStatus(5) } returns ProcessStatus.FINISHED
            assertFalse(admission.admittedByLiveParent(serverDerivedParent = true, parentProcessId = 5))

            assertFalse(admission.admittedByLiveParent(serverDerivedParent = true, parentProcessId = null))
        }
}
