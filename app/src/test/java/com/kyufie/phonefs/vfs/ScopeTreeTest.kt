package com.kyufie.phonefs.vfs

import org.junit.Assert.assertEquals
import org.junit.Test

class ScopeTreeTest {
    private val tree = ScopeTree.fromEntries(
        listOf("/net/\t", "/net/wifi/\t", "/net/wifi/ssid\tr", "/net/bt\trw", "/screen\trw")
    )

    private fun scope(value: String) = AccessScope.parse(value)!!.grants

    private fun text(grants: Set<AccessScope.Grant>) = AccessScope(grants).toString()

    @Test
    fun `granting a directory replaces grants below it`() {
        assertEquals("r:/net", text(tree.set(scope("r:/net/bt"), listOf("net"), 'r', true)))
    }

    @Test
    fun `revoking inside a directory keeps the siblings and other flags`() {
        val result = tree.set(scope("rw:/"), listOf("net", "wifi"), 'r', false)
        assertEquals("w:/,r:/net/bt,r:/screen", text(result))
        assertEquals(GrantState.PARTIAL, tree.state(result, listOf("net"), 'r'))
        assertEquals(GrantState.NONE, tree.state(result, listOf("net", "wifi"), 'r'))
    }

    @Test
    fun `keep grants for paths missing from the tree`() {
        val result = tree.set(scope("r:/gone"), listOf("screen"), 'w', true)
        assertEquals("r:/gone,w:/screen", text(result))
    }
}
