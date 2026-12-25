package com.gxstar.stargallery.ui.photos.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class FilterCriteriaTest {

    @Test
    fun from_noDimensionSelection_returnsNull() {
        assertNull(FilterCriteria.from(FilterState()))
        assertNull(
            FilterCriteria.from(
                FilterState(favoritesOnly = true, searchQuery = "IMG")
            )
        )
        assertNull(
            FilterCriteria.from(
                FilterState(selections = mapOf(FilterDimensionId.CAMERA_MAKE to emptySet()))
            )
        )
    }

    @Test
    fun from_keepsOnlyNonEmptySelectionsAndRoundTrips() {
        val state = FilterState(
            selections = mapOf(
                FilterDimensionId.CAMERA_MAKE to setOf("Canon", ""),
                FilterDimensionId.CAMERA_MODEL to emptySet(),
                FilterDimensionId.LENS_MODEL to setOf("RF24-70mm F2.8 L IS USM")
            )
        )
        val criteria = FilterCriteria.from(state)!!

        assertEquals(
            mapOf(
                "CAMERA_MAKE" to listOf("Canon", ""),
                "LENS_MODEL" to listOf("RF24-70mm F2.8 L IS USM")
            ),
            criteria.selections
        )
        assertEquals(setOf("Canon", ""), criteria.selectionOf(FilterDimensionId.CAMERA_MAKE))
        assertEquals(emptySet<String>(), criteria.selectionOf(FilterDimensionId.CAMERA_MODEL))
        assertFalse(criteria.isEmpty)
    }
}
