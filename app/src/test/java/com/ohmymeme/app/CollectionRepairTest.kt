package com.ohmymeme.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionRepairTest {
    private fun row(id: Long, name: String, parentId: Long? = null) =
        CollectionRepair.Row(id, name, parentId)

    @Test
    fun mergesSameNameSameParentKeepingSmallestId() {
        val plan = CollectionRepair.plan(listOf(row(1, "A"), row(2, "A"), row(3, "B")))

        assertEquals(mapOf(1L to 1L, 2L to 1L, 3L to 3L), plan.canonical)
        assertEquals(listOf(2L), plan.duplicates)
    }

    @Test
    fun keepsSameNameUnderDifferentParents() {
        val plan = CollectionRepair.plan(
            listOf(
                row(1, "A"),
                row(2, "B"),
                row(3, "Child", 1),
                row(4, "Child", 2)
            )
        )

        assertEquals(mapOf(1L to 1L, 2L to 2L, 3L to 3L, 4L to 4L), plan.canonical)
        assertTrue(plan.duplicates.isEmpty())
    }

    @Test
    fun foldsAsciiCaseOnlyLikeSqliteNoCase() {
        val plan = CollectionRepair.plan(
            listOf(row(1, "Meme"), row(2, "meme"), row(3, "Ä"), row(4, "ä"))
        )

        assertEquals(mapOf(1L to 1L, 2L to 1L, 3L to 3L, 4L to 4L), plan.canonical)
        assertEquals(listOf(2L), plan.duplicates)
    }

    @Test
    fun mergesChildrenOfDuplicateParentsIntoCanonicalChild() {
        val plan = CollectionRepair.plan(
            listOf(
                row(1, "P"),
                row(2, "P"),
                row(3, "C", 1),
                row(4, "C", 2),
                row(5, "Q")
            )
        )

        assertEquals(mapOf(1L to 1L, 2L to 1L, 3L to 3L, 4L to 3L, 5L to 5L), plan.canonical)
        assertEquals(listOf(2L, 4L), plan.duplicates)
    }

    @Test
    fun treatsNullAndZeroParentAsSameRoot() {
        val plan = CollectionRepair.plan(listOf(row(1, "A"), row(2, "A", 0)))

        assertEquals(mapOf(1L to 1L, 2L to 1L), plan.canonical)
        assertEquals(listOf(2L), plan.duplicates)
    }

    @Test
    fun sortsByDepthSoParentDuplicatesAreResolvedBeforeChildren() {
        val plan = CollectionRepair.plan(
            listOf(
                row(1, "Child", 5),
                row(2, "Child", 6),
                row(5, "Parent"),
                row(6, "Parent")
            )
        )

        assertEquals(mapOf(5L to 5L, 6L to 5L, 1L to 1L, 2L to 1L), plan.canonical)
        assertEquals(listOf(2L, 6L), plan.duplicates)
    }

    @Test
    fun mergesSameNameUnderSameMissingParent() {
        val plan = CollectionRepair.plan(listOf(row(1, "X", 99), row(2, "X", 99), row(3, "X", 100)))

        assertEquals(mapOf(1L to 1L, 2L to 1L, 3L to 3L), plan.canonical)
        assertEquals(listOf(2L), plan.duplicates)
    }

    @Test
    fun returnsIdentityMapWhenNoDuplicates() {
        val plan = CollectionRepair.plan(listOf(row(1, "A"), row(2, "B"), row(3, "C", 1)))

        assertEquals(mapOf(1L to 1L, 2L to 2L, 3L to 3L), plan.canonical)
        assertTrue(plan.duplicates.isEmpty())
    }

    @Test
    fun emptyInputProducesEmptyPlan() {
        val plan = CollectionRepair.plan(emptyList())

        assertTrue(plan.canonical.isEmpty())
        assertTrue(plan.duplicates.isEmpty())
    }

    @Test
    fun reportListsDuplicateGroupsAndExtraRowCount() {
        val report = CollectionRepair.report(
            listOf(row(1, "A"), row(2, "A"), row(3, "B"), row(4, "B"), row(5, "B"))
        )

        assertEquals(3, report.extraRows)
        assertEquals(
            listOf(
                CollectionRepair.DuplicateGroup("A", null, 2),
                CollectionRepair.DuplicateGroup("B", null, 3)
            ),
            report.groups
        )
    }

    @Test
    fun reportResolvesParentNameThroughCanonicalParent() {
        val report = CollectionRepair.report(
            listOf(row(1, "P"), row(2, "P"), row(3, "C", 1), row(4, "C", 2))
        )

        assertEquals(2, report.extraRows)
        assertEquals(
            listOf(
                CollectionRepair.DuplicateGroup("P", null, 2),
                CollectionRepair.DuplicateGroup("C", "P", 2)
            ),
            report.groups
        )
    }

    @Test
    fun reportIsEmptyWhenNoDuplicates() {
        val report = CollectionRepair.report(listOf(row(1, "A"), row(2, "B"), row(3, "C", 1)))

        assertTrue(report.groups.isEmpty())
        assertEquals(0, report.extraRows)
    }

    @Test
    fun cyclicParentsStillKeepSmallestId() {
        val plan = CollectionRepair.plan(
            listOf(
                row(1, "X", 2),
                row(2, "Y", 1),
                row(3, "X", 2),
                row(4, "Y", 1)
            )
        )

        assertEquals(mapOf(1L to 1L, 2L to 2L, 3L to 1L, 4L to 2L), plan.canonical)
        assertEquals(listOf(3L, 4L), plan.duplicates)
    }

    @Test
    fun selfReferencingDuplicateGroupKeepsSmallestId() {
        val plan = CollectionRepair.plan(listOf(row(1, "A", 2), row(2, "A", 2)))

        assertEquals(mapOf(1L to 1L, 2L to 1L), plan.canonical)
        assertEquals(listOf(2L), plan.duplicates)
    }
}
