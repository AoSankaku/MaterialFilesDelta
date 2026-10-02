/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.Parcelable
import java8.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.Mockito

class TrailDataSnapshotTest {

    @Test
    fun snapshotPreservesPendingStateWithoutConsumingOriginal() {
        val path = path("path")
        val scrollState = Mockito.mock(Parcelable::class.java)
        val trailData = TrailData.of(path).snapshot(scrollState)

        val snapshot = trailData.snapshot()

        assertSame(scrollState, snapshot.pendingState)
        assertSame(scrollState, trailData.pendingState)
        assertNull(snapshot.pendingState)
        assertNull(trailData.pendingState)
    }

    @Test
    fun snapshotPreservesCurrentIndexAndHistoricalScrollStates() {
        val root = path("root")
        val parent = path("parent", root)
        val child = path("child", parent)
        val rootScrollState = Mockito.mock(Parcelable::class.java)
        val parentScrollState = Mockito.mock(Parcelable::class.java)
        val childScrollState = Mockito.mock(Parcelable::class.java)

        val atChild = TrailData.of(child).snapshot(childScrollState)
        val atParent = atChild.navigateTo(childScrollState, parent)
        val atRoot = atParent.navigateTo(parentScrollState, root)
        val snapshot = atRoot.snapshot(rootScrollState)

        assertEquals(listOf(root, parent, child), snapshot.trail)
        assertEquals(0, snapshot.currentIndex)
        assertSame(root, snapshot.currentPath)

        val restoredAtParent = snapshot.navigateTo(rootScrollState, parent)
        assertEquals(1, restoredAtParent.currentIndex)
        assertSame(parentScrollState, restoredAtParent.pendingState)

        val restoredAtChild = restoredAtParent.navigateTo(parentScrollState, child)
        assertEquals(2, restoredAtChild.currentIndex)
        assertSame(childScrollState, restoredAtChild.pendingState)
    }

    @Test
    fun snapshotsHaveIndependentStateLists() {
        val scrollState = Mockito.mock(Parcelable::class.java)
        val replacementScrollState = Mockito.mock(Parcelable::class.java)
        val trailData = TrailData.of(path("path")).snapshot(scrollState)
        val firstSnapshot = trailData.snapshot()
        val secondSnapshot = trailData.snapshot()

        assertSame(scrollState, firstSnapshot.pendingState)
        firstSnapshot.saveScrollState(replacementScrollState)
        assertSame(scrollState, secondSnapshot.pendingState)
        assertSame(scrollState, trailData.pendingState)
        assertSame(replacementScrollState, firstSnapshot.pendingState)
        assertNull(firstSnapshot.pendingState)
    }

    private fun path(name: String, parent: Path? = null): Path =
        Mockito.mock(Path::class.java).also {
            Mockito.`when`(it.parent).thenReturn(parent)
            Mockito.`when`(it.toString()).thenReturn(name)
        }
}
