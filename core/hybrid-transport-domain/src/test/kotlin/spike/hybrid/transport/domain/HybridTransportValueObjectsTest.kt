package spike.hybrid.transport.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class HybridTransportValueObjectsTest {

    @Test
    fun `LogicalLinkId must not be blank`() {
        assertThrows<IllegalArgumentException> { LogicalLinkId("") }
        assertThrows<IllegalArgumentException> { LogicalLinkId("   ") }
        assertEquals("link-1", LogicalLinkId("link-1").value)
    }

    @Test
    fun `PhysicalLinkId must not be blank`() {
        assertThrows<IllegalArgumentException> { PhysicalLinkId("") }
        assertThrows<IllegalArgumentException> { PhysicalLinkId("   ") }
        assertEquals("phy-1", PhysicalLinkId("phy-1").value)
    }

    @Test
    fun `UpgradeAttemptId must not be blank`() {
        assertThrows<IllegalArgumentException> { UpgradeAttemptId("") }
        assertThrows<IllegalArgumentException> { UpgradeAttemptId("   ") }
        assertEquals("up-1", UpgradeAttemptId("up-1").value)
    }

    @Test
    fun `TransportSwitchId must not be blank`() {
        assertThrows<IllegalArgumentException> { TransportSwitchId("") }
        assertThrows<IllegalArgumentException> { TransportSwitchId("   ") }
        assertEquals("sw-1", TransportSwitchId("sw-1").value)
    }

    @Test
    fun `TransportBindingId must not be blank`() {
        assertThrows<IllegalArgumentException> { TransportBindingId("") }
        assertThrows<IllegalArgumentException> { TransportBindingId("   ") }
        assertEquals("bind-1", TransportBindingId("bind-1").value)
    }

    @Test
    fun `TransportEpoch validation and monotonicity`() {
        assertThrows<IllegalArgumentException> { TransportEpoch(-1L) }

        val epoch0 = TransportEpoch.initial()
        assertEquals(0L, epoch0.value)

        val epoch1 = epoch0.next()
        assertEquals(1L, epoch1.value)

        val epoch2 = epoch1.next()
        assertEquals(2L, epoch2.value)

        assertTrue(epoch0 < epoch1)
        assertTrue(epoch1 < epoch2)
        assertEquals(0, epoch1.compareTo(TransportEpoch(1L)))
    }

    @Test
    fun `TransportEpoch next increments by exactly one`() {
        assertEquals(TransportEpoch(42L), TransportEpoch(41L).next())
        assertEquals(TransportEpoch(Long.MAX_VALUE), TransportEpoch(Long.MAX_VALUE - 1L).next())
    }

    @Test
    fun `TransportEpoch next at Long MAX_VALUE throws overflow`() {
        val max = TransportEpoch(Long.MAX_VALUE)
        val ex = assertThrows<IllegalStateException> { max.next() }
        assertEquals("TransportEpoch overflow", ex.message)
        assertEquals(Long.MAX_VALUE, max.value)
    }
}
