package me.leaver.rexpocket.ui

import me.leaver.rexpocket.core.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostFilterTest {
    private val saved = listOf("host-a", "host-b", "host-c", "host-d")

    private fun visible(filter: HostFilter, states: Map<String, Phase>): List<String> =
        saved.filter { filter.includes(it, states[it]) }

    @Test
    fun `all hosts includes offline failed and not yet connected hosts in saved order`() {
        val states = mapOf("host-a" to Phase.Live, "host-b" to Phase.Failed, "host-c" to Phase.Idle)

        assertEquals(saved, visible(HostFilter(), states))
    }

    @Test
    fun `online hosts follows live connection transitions without changing the saved selection`() {
        val filter = HostFilter(HostFilterMode.Online, setOf("host-a", "host-c"))
        val states = mapOf("host-a" to Phase.Connecting, "host-b" to Phase.Live, "host-c" to Phase.Reconnecting)

        assertEquals(listOf("host-b"), visible(filter, states))
        assertEquals(listOf("host-a", "host-c"), visible(filter, states + mapOf(
            "host-a" to Phase.Live, "host-b" to Phase.Failed, "host-c" to Phase.Live,
        )))
        assertEquals(setOf("host-a", "host-c"), filter.selectedHostIds)
    }

    @Test
    fun `unchecking one host starts a manual selection and leaves the other hosts visible`() {
        val filter = HostFilter().toggle("host-b", saved)

        assertEquals(HostFilterMode.Selected, filter.mode)
        assertEquals(listOf("host-a", "host-c", "host-d"), visible(filter, emptyMap()))
        assertFalse(filter.isSelected("host-b"))
    }

    @Test
    fun `manual selection survives switching through all and online modes`() {
        val manual = HostFilter(HostFilterMode.Selected, setOf("host-a", "host-c"))
        val restored = manual.selectMode(HostFilterMode.All, saved)
            .selectMode(HostFilterMode.Online, saved)
            .selectMode(HostFilterMode.Selected, saved)

        assertEquals(manual, restored)
        assertEquals(listOf("host-a", "host-c"), visible(restored, mapOf("host-a" to Phase.Failed)))
    }

    @Test
    fun `selecting the manual mode snapshots saved ids so new hosts are not silently selected`() {
        val filter = HostFilter().selectMode(HostFilterMode.Selected, saved)

        assertEquals(saved.toSet(), filter.selectedHostIds)
        assertFalse(filter.includes("new-host", Phase.Live))
    }

    @Test
    fun `empty and deleted selections stay empty until the user changes the filter`() {
        val empty = saved.fold(HostFilter()) { filter, hostId -> filter.toggle(hostId, saved) }
        val deleted = HostFilter(HostFilterMode.Selected, setOf("deleted-host"))

        assertEquals(emptyList<String>(), visible(empty, saved.associateWith { Phase.Live }))
        assertEquals(emptyList<String>(), visible(deleted, saved.associateWith { Phase.Live }))
        assertEquals(saved, visible(empty.selectMode(HostFilterMode.All, saved), emptyMap()))
        assertEquals(emptySet<String>(), empty.selectMode(HostFilterMode.All, saved).selectedHostIds)
    }

    @Test
    fun `selecting a hidden offline host reveals it without requiring a live connection`() {
        val filter = HostFilter(HostFilterMode.Selected, setOf("host-a"))
            .toggle("host-c", saved)

        assertTrue(filter.includes("host-c", Phase.Failed))
        assertEquals(listOf("host-a", "host-c"), visible(filter, emptyMap()))
    }
}
